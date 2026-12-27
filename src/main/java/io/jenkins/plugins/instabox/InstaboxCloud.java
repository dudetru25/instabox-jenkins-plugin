package io.jenkins.plugins.instabox;

import hudson.Extension;
import hudson.model.Descriptor;
import hudson.model.Label;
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
    // Retained for legacy XML migration and operator compatibility.
    @Deprecated
    private String label;

    @Deprecated
    private String template;

    @Deprecated
    private String remoteFs;

    @Deprecated
    private String initializationCommand;

    @Deprecated
    private int vcpus;

    @Deprecated
    private int memoryMiB;

    @Deprecated
    private int diskGiB;

    @Deprecated
    private int maxRunMinutes;

    @Deprecated
    private int resizeDiskGiB;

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
        if (hasLegacyProfile()) diskGiB = 20;
    }

    /** Compatibility for site operators which still manage the original single-profile cloud. */
    @Deprecated
    public InstaboxCloud(
            String name,
            String endpoint,
            String credentialsId,
            String label,
            String template,
            String remoteFs,
            String initializationCommand,
            int maxAgents,
            int vcpus,
            int memoryMiB,
            int diskGiB,
            int maxRunMinutes) {
        this(
                name,
                endpoint,
                credentialsId,
                maxAgents,
                List.of(migrateLegacyProfile(
                        label, template, remoteFs, initializationCommand, vcpus, memoryMiB, diskGiB, maxRunMinutes)));
        this.diskGiB = diskGiB;
    }

    private static InstaboxProfile migrateLegacyProfile(
            String label,
            String template,
            String remoteFs,
            String initializationCommand,
            int vcpus,
            int memoryMiB,
            int diskGiB,
            int maxRunMinutes) {
        if (diskGiB != 20) {
            throw new IllegalArgumentException(
                    "Legacy creation disk must match the included 20 GiB disk; use resizeDiskGiB for growth");
        }
        InstaboxValidation.range(vcpus, 1, 32, "legacy CPU count");
        InstaboxValidation.range(memoryMiB, 1024, 65536, "legacy memory");
        String directory = InstaboxValidation.legacyPath(remoteFs);
        return new InstaboxProfile(
                "legacy",
                label,
                template,
                vcpus,
                memoryMiB,
                directory,
                directory + "/tmp",
                "java",
                initializationCommand,
                0,
                maxRunMinutes,
                10,
                300);
    }

    private Object readResolve() {
        if (profiles == null) {
            profiles = List.of(migrateLegacyProfile(
                    label, template, remoteFs, initializationCommand, vcpus, memoryMiB, diskGiB, maxRunMinutes));
            profiles.getFirst().setResizeDiskGiB(resizeDiskGiB);
        }
        InstaboxValidation.validateEndpoint(endpoint);
        InstaboxValidation.required(credentialsId, "credential reference");
        InstaboxValidation.range(maxAgents, 1, InstaboxValidation.MAX_AGENTS, "agent limit");
        profiles = validateProfiles(profiles);
        if (hasLegacyProfile() && diskGiB == 0) diskGiB = 20;
        label = template = remoteFs = initializationCommand = null;
        vcpus = memoryMiB = maxRunMinutes = resizeDiskGiB = 0;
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

    private boolean hasLegacyProfile() {
        InstaboxProfile profile = profiles.getFirst();
        return profiles.size() == 1
                && "legacy".equals(profile.getName())
                && profile.getVcpus() > 0
                && profile.getMaxAgents() == 0
                && "java".equals(profile.getJavaExecutable())
                && profile.getTempDirectory().equals(profile.getRemoteFs() + "/tmp")
                && profile.getProvisioningTimeoutMinutes() == 10
                && profile.getBootstrapTimeoutSeconds() == 300;
    }

    private InstaboxProfile legacyProfile() {
        if (!hasLegacyProfile() || diskGiB != 20) {
            throw new IllegalStateException(
                    "Flat cloud access requires an unchanged legacy profile; use getProfiles()");
        }
        return profiles.getFirst();
    }

    @Deprecated
    public String getLabel() {
        return legacyProfile().getLabels();
    }

    @Deprecated
    public String getTemplate() {
        return legacyProfile().getTemplate();
    }

    @Deprecated
    public String getRemoteFs() {
        return legacyProfile().getRemoteFs();
    }

    @Deprecated
    public String getInitializationCommand() {
        return legacyProfile().getInitializationCommand();
    }

    @Deprecated
    public int getVcpus() {
        return legacyProfile().getVcpus();
    }

    @Deprecated
    public int getMemoryMiB() {
        return legacyProfile().getMemoryMiB();
    }

    @Deprecated
    public int getDiskGiB() {
        legacyProfile();
        return diskGiB;
    }

    @Deprecated
    public int getResizeDiskGiB() {
        return legacyProfile().getResizeDiskGiB();
    }

    @Deprecated
    public void setResizeDiskGiB(int value) {
        legacyProfile().setResizeDiskGiB(value);
    }

    @Deprecated
    public int getMaxRunMinutes() {
        return legacyProfile().getMaxRunMinutes();
    }

    private InstaboxProfile selectProfile(Label requested) {
        return profiles.stream()
                .filter(profile -> profile.matches(requested))
                .findFirst()
                .orElse(null);
    }

    @Override
    public boolean canProvision(Label requested) {
        return selectProfile(requested) != null;
    }

    @Override
    public synchronized Collection<NodeProvisioner.PlannedNode> provision(Label requested, int excessWorkload) {
        InstaboxProfile profile = selectProfile(requested);
        if (profile == null || excessWorkload <= 0) return List.of();
        if (profileUnavailable(profile)) return List.of();
        long now = System.currentTimeMillis();
        int slots = availableCapacity(Jenkins.get(), profile);
        int count = Math.min(excessWorkload, Math.max(0, slots));
        List<NodeProvisioner.PlannedNode> result = new ArrayList<>();
        for (int index = 0; index < count; index++) {
            String nodeName = "instabox-" + UUID.randomUUID();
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

    /** Trusted admission calls this once per durable attempt, then allocates node(returnedName). */
    public synchronized String provisionConfiguredAgent(String requestId, Map<String, ?> configuration)
            throws IOException, Descriptor.FormException {
        return provisionConfiguredAgent(requestId, configuration, null, null);
    }

    synchronized String provisionConfiguredAgent(
            String requestId, Map<String, ?> configuration, String workflowConfiguration, String sourceSha)
            throws IOException, Descriptor.FormException {
        Jenkins.get().checkPermission(Jenkins.ADMINISTER);
        InstaboxMachineConfiguration machine = InstaboxMachineConfiguration.fromMap(configuration);
        return provisionOwnedAgent(requestId, machine, null, workflowConfiguration, sourceSha, null);
    }

    synchronized String reserveProfileAgent(
            String requestId, String profileLabel, String workflowConfiguration, String sourceSha)
            throws IOException, Descriptor.FormException {
        Jenkins.get().checkPermission(Jenkins.ADMINISTER);
        return provisionOwnedAgent(requestId, null, profileLabel, workflowConfiguration, sourceSha, null);
    }

    synchronized String provisionOwnedAgent(
            String requestId,
            InstaboxMachineConfiguration machine,
            String profileLabel,
            String workflowConfiguration,
            String sourceSha,
            hudson.model.Run<?, ?> owner)
            throws IOException, Descriptor.FormException {
        Jenkins jenkins = Jenkins.get();
        jenkins.checkPermission(Jenkins.ADMINISTER);
        InstaboxProfile reservedProfile = profileLabel == null ? null : profileForReservation(profileLabel);
        if (requestId == null || !requestId.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,127}")) {
            throw new IllegalArgumentException("A durable admission request ID is required");
        }
        String nodeName = configuredNodeName(name, requestId);
        var existing = jenkins.getNode(nodeName);
        if (existing != null) {
            if (!(existing instanceof InstaboxAgent agent)
                    || !name.equals(agent.getCloudName())
                    || !agent.matchesRequest(requestId, machine)
                    || (reservedProfile != null && !agent.matchesLaunchSettings(reservedProfile))) {
                throw new IllegalArgumentException(
                        "Admission request conflicts with its persisted machine configuration");
            }
            if (agent.isRetiring() || agent.isUsed())
                throw new IOException("Admission request agent is already used or retiring");
            if (owner != null) agent.bindOwner(owner, sourceSha);
            return nodeName;
        }
        InstaboxProfile profile = reservedProfile;
        if (profile == null) {
            validateConfiguration(machine);
            profile = configuredProfile();
        }
        if (profileUnavailable(profile))
            throw new IOException("Configured profile is blocked; check cloud diagnostics");
        if (availableCapacity(jenkins, profile) == 0) throw new CapacityUnavailableException();
        String machineName = InstaboxMachineName.forBuild(nodeName, workflowConfiguration, sourceSha);
        if (reservedProfile != null && machineName.equals(nodeName)) {
            throw new IllegalArgumentException("A profile reservation requires an admitted machine name");
        }
        var agent = new InstaboxAgent(nodeName, this, profile, requestId, machine, machineName);
        if (owner != null) agent.bindOwner(owner, sourceSha);
        jenkins.addNode(agent);
        return nodeName;
    }

    static String configuredNodeName(String cloudName, String requestId) {
        return "instabox-"
                + UUID.nameUUIDFromBytes(
                        (cloudName + ":" + requestId).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    InstaboxProfile profileForReservation(String label) {
        InstaboxProfile profile = selectProfile(Label.parseExpression(label));
        if (profile == null) throw new IllegalArgumentException("No InstaBox profile matches the admitted label");
        return profile;
    }

    private InstaboxProfile configuredProfile() {
        if (profiles.size() != 1 || profiles.getFirst().getVcpus() == 0) {
            throw new IllegalArgumentException(
                    "Per-request configuration requires one profile with explicit CPU and memory ceilings");
        }
        return profiles.getFirst();
    }

    void validateConfiguration(InstaboxMachineConfiguration machine) {
        InstaboxProfile profile = configuredProfile();
        if (InstaboxWindows.matches(profile.getTemplate())) {
            InstaboxWindows.validateSize(machine.getVcpus(), machine.getMemoryMiB());
        }
        if (machine.getVcpus() > profile.getVcpus()
                || machine.getMemoryMiB() > profile.getMemoryMiB()
                || machine.getDiskGiB() > Math.max(20, profile.getResizeDiskGiB())) {
            throw new IllegalArgumentException(
                    "Machine configuration exceeds the profile CPU, memory or storage ceiling");
        }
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
