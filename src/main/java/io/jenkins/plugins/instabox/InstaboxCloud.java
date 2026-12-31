package io.jenkins.plugins.instabox;

import hudson.Extension;
import hudson.model.Descriptor;
import hudson.model.Label;
import hudson.model.Run;
import hudson.slaves.Cloud;
import hudson.slaves.NodeProvisioner;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import jenkins.model.Jenkins;
import org.kohsuke.stapler.DataBoundConstructor;

/** Profiles share one bounded cloud and use native Jenkins label scheduling. */
public final class InstaboxCloud extends Cloud {
    private final String endpoint;
    private final String credentialsId;
    private final int maxAgents;
    private List<InstaboxProfile> profiles;

    private transient Map<String, Pending> pending;
    private transient Map<String, Failure> failures;

    private record Pending(String profile, long createdAt) {}

    private record Failure(long retryAt, boolean requiresReconfiguration, String reason) {}

    @DataBoundConstructor
    public InstaboxCloud(
            String name, String endpoint, String credentialsId, int maxAgents, List<InstaboxProfile> profiles) {
        super(InstaboxValidation.required(name, "name"));
        this.endpoint = InstaboxValidation.validateEndpoint(endpoint);
        this.credentialsId = InstaboxValidation.required(credentialsId, "credential reference");
        this.maxAgents = InstaboxValidation.range(maxAgents, 1, InstaboxValidation.MAX_AGENTS, "agent limit");
        this.profiles = validateProfiles(profiles);
        this.profiles.forEach(InstaboxProfile::requireNativeAgent);
    }

    private Object readResolve() {
        InstaboxValidation.validateEndpoint(endpoint);
        InstaboxValidation.required(credentialsId, "credential reference");
        InstaboxValidation.range(maxAgents, 1, InstaboxValidation.MAX_AGENTS, "agent limit");
        profiles = validateProfiles(profiles);
        return this;
    }

    private static List<InstaboxProfile> validateProfiles(List<InstaboxProfile> values) {
        if (values == null || values.isEmpty()) throw new IllegalArgumentException("At least one profile is required");
        var names = new HashSet<String>();
        var counts = new HashMap<String, Integer>();
        for (var profile : values) {
            if (profile == null || !names.add(profile.getName()))
                throw new IllegalArgumentException("Duplicate or missing profile");
            profile.labelAtoms().forEach(atom -> counts.merge(atom, 1, Integer::sum));
        }
        for (var profile : values) {
            if (profile.labelAtoms().stream().noneMatch(atom -> counts.get(atom) == 1)) {
                throw new IllegalArgumentException("Each profile requires a unique label atom");
            }
        }
        return List.copyOf(values);
    }

    public String getEndpoint() {
        return endpoint;
    }

    public String getCredentialsId() {
        return credentialsId;
    }

    public int getMaxAgents() {
        return maxAgents;
    }

    public List<InstaboxProfile> getProfiles() {
        return profiles;
    }

    private InstaboxProfile selectProfile(Label requested) {
        // Keep older cloud configurations readable for cleanup. Never allocate a Mac profile.
        return profiles.stream()
                .filter(profile -> !profile.usesMacRunner() && profile.matches(requested))
                .findFirst()
                .orElse(null);
    }

    @Override
    public boolean canProvision(CloudState state) {
        return selectProfile(state.getLabel()) != null;
    }

    @Override
    public synchronized Collection<NodeProvisioner.PlannedNode> provision(CloudState state, int excessWorkload) {
        InstaboxProfile profile = selectProfile(state.getLabel());
        if (profile == null || excessWorkload <= 0) return List.of();
        if (profileUnavailable(profile)) return List.of();
        long now = System.currentTimeMillis();
        int slots = availableCapacity(Jenkins.get(), profile);
        int count = Math.min(excessWorkload, slots);
        List<NodeProvisioner.PlannedNode> result = new ArrayList<>();
        for (int index = 0; index < count; index++) {
            String nodeName = InstaboxMachineName.PREFIX + UUID.randomUUID();
            try {
                InstaboxAgent agent = new InstaboxAgent(nodeName, this, profile);
                pending.put(nodeName, new Pending(profile.getName(), now));
                result.add(new NodeProvisioner.PlannedNode(nodeName, CompletableFuture.completedFuture(agent), 1));
            } catch (IOException | Descriptor.FormException error) {
                throw new IllegalStateException("Cannot prepare InstaBox node", error);
            }
        }
        return result;
    }

    /** Reserve one node for the admitted run, binding ownership before Jenkins can start the launcher. */
    synchronized String provisionOwnedAgent(InstaboxBuildConfiguration admission, Run<?, ?> owner)
            throws IOException, Descriptor.FormException {
        Jenkins jenkins = Jenkins.get();
        jenkins.checkPermission(Jenkins.ADMINISTER);
        if (!name.equals(admission.getCloudName()) || !admission.getBuildId().equals(owner.getExternalizableId())) {
            throw new IOException("InstaBox admission does not match the cloud and build");
        }
        String nodeName = admission.getExpectedNodeName();
        String label = admission.getProfileLabel();
        InstaboxProfile reservedProfile = label == null ? null : profileForReservation(label);
        var existing = jenkins.getNode(nodeName);
        if (existing != null) {
            if (!(existing instanceof InstaboxAgent agent)
                    || !admission.ownsReservation(owner, agent)
                    || (reservedProfile != null && !agent.matchesLaunchSettings(reservedProfile))) {
                throw new IllegalArgumentException(
                        "Admission request conflicts with its saved owner or machine configuration");
            }
            if (agent.isRetiring() || agent.isUsed())
                throw new IOException("Admission request agent is already used or retiring");
            return nodeName;
        }
        InstaboxProfile profile =
                reservedProfile == null ? profileForConfiguration(admission.machineConfiguration()) : reservedProfile;
        if (profileUnavailable(profile))
            throw new IOException("Configured profile is blocked; check cloud diagnostics");
        if (availableCapacity(jenkins, profile) == 0) throw new CapacityUnavailableException();
        var agent = new InstaboxAgent(nodeName, this, profile, admission);
        agent.bindOwner(owner, admission.getSourceSha());
        jenkins.addNode(agent);
        return nodeName;
    }

    InstaboxProfile profileForReservation(String label) {
        InstaboxProfile profile = selectProfile(Label.parseExpression(label));
        if (profile == null) throw new IllegalArgumentException("No InstaBox profile matches the admitted label");
        return profile;
    }

    InstaboxProfile profileForConfiguration(InstaboxMachineConfiguration machine) {
        if (profiles.size() != 1 || profiles.getFirst().getVcpus() == 0) {
            throw new IllegalArgumentException(
                    "Per-request configuration requires one profile with explicit CPU and memory ceilings");
        }
        InstaboxProfile profile = profiles.getFirst();
        profile.requireNativeAgent();
        if (InstaboxWindows.matches(profile.getTemplate())) {
            InstaboxWindows.validateSize(machine.getVcpus(), machine.getMemoryMiB());
        }
        if (machine.getVcpus() > profile.getVcpus()
                || machine.getMemoryMiB() > profile.getMemoryMiB()
                || machine.getDiskGiB() > Math.max(InstaboxValidation.INCLUDED_DISK_GIB, profile.getResizeDiskGiB())) {
            throw new IllegalArgumentException(
                    "Machine configuration exceeds the profile CPU, memory or storage ceiling");
        }
        return profile;
    }

    public static final class CapacityUnavailableException extends IOException {
        CapacityUnavailableException() {
            super("Cloud agent limit reached; defer the unallocated request");
        }
    }

    private boolean profileUnavailable(InstaboxProfile profile) {
        Failure failure = failures == null ? null : failures.get(profile.getName());
        return failure != null && (failure.requiresReconfiguration() || System.currentTimeMillis() < failure.retryAt());
    }

    private int availableCapacity(Jenkins jenkins, InstaboxProfile profile) {
        if (pending == null) pending = new HashMap<>();
        long now = System.currentTimeMillis();
        pending.entrySet()
                .removeIf(entry -> jenkins.getNode(entry.getKey()) != null
                        || now - entry.getValue().createdAt() > 300_000);
        List<InstaboxAgent> active = jenkins.getNodes().stream()
                .filter(node -> node instanceof InstaboxAgent agent && name.equals(agent.getCloudName()))
                .map(node -> (InstaboxAgent) node)
                .toList();
        int slots = maxAgents - active.size() - pending.size();
        if (profile.getMaxAgents() > 0) {
            long used = active.stream()
                            .filter(agent -> profile.getName().equals(agent.getProfileName()))
                            .count()
                    + pending.values().stream()
                            .filter(value -> profile.getName().equals(value.profile()))
                            .count();
            slots = Math.min(slots, profile.getMaxAgents() - (int) used);
        }
        return Math.max(0, slots);
    }

    /** A short build can finish before another capacity check sees that its planned node was registered. */
    synchronized void releasePending(String nodeName) {
        if (pending != null) pending.remove(nodeName);
    }

    synchronized void recordFailure(String profile, InstaboxClient.ApiException error) {
        recordLaunchFailure(profile, "HTTP " + error.statusCode());
    }

    synchronized void recordLaunchFailure(String profile, String reason) {
        if (failures == null) failures = new HashMap<>();
        Failure previous = failures.get(profile);
        if (previous != null && previous.requiresReconfiguration()) return;
        failures.put(
                profile,
                new Failure(
                        System.currentTimeMillis() + 60_000,
                        false,
                        "Profile " + profile + ": " + reason + "; retry delayed for one minute"));
    }

    synchronized void recordConfigurationFailure(InstaboxAgent agent, String stage) {
        InstaboxProfile profile = profiles.stream()
                .filter(value -> value.getName().equals(agent.getProfileName()))
                .findFirst()
                .orElse(null);
        // An old launch must not block a profile whose settings have already been corrected.
        if (profile == null || !agent.matchesLaunchSettings(profile)) return;
        if (failures == null) failures = new HashMap<>();
        failures.put(
                profile.getName(),
                new Failure(
                        0,
                        true,
                        "Profile " + profile.getName() + ": " + stage
                                + " failed; automatic provisioning stopped. Save the cloud configuration to retry"));
    }

    public synchronized String getProvisioningProblem() {
        return failures == null
                ? ""
                : String.join(
                        ". ", failures.values().stream().map(Failure::reason).toList());
    }

    synchronized void clearFailure(String profile) {
        if (failures != null) {
            Failure previous = failures.get(profile);
            if (previous != null && !previous.requiresReconfiguration()) failures.remove(profile);
        }
    }

    @Extension
    public static final class DescriptorImpl extends Descriptor<Cloud> {
        @Override
        public String getDisplayName() {
            return "InstaBox";
        }
    }
}
