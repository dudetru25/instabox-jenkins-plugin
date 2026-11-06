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
    // Retained only to load cloud XML written before profiles existed.
    @Deprecated private String label;
    @Deprecated private String template;
    @Deprecated private String remoteFs;
    @Deprecated private String initializationCommand;
    @Deprecated private int vcpus;
    @Deprecated private int memoryMiB;
    @Deprecated private int diskGiB;
    @Deprecated private int maxRunMinutes;
    private transient Map<String, Pending> pending;
    private transient Map<String, Failure> failures;
    private record Pending(String profile, long createdAt) {}
    private record Failure(long retryAt, String reason) {}

    @DataBoundConstructor
    public InstaboxCloud(String name, String endpoint, String credentialsId, int maxAgents,
            List<InstaboxProfile> profiles) {
        super(InstaboxValidation.required(name, "name"));
        this.endpoint = InstaboxValidation.validateEndpoint(endpoint);
        this.credentialsId = InstaboxValidation.required(credentialsId, "credential reference");
        this.maxAgents = InstaboxValidation.range(maxAgents, 1, 20, "agent limit");
        this.profiles = validateProfiles(profiles);
    }

    /** Compatibility for callers of the original configuration constructor. */
    public InstaboxCloud(String name, String endpoint, String credentialsId, String label, String template,
            String remoteFs, String initializationCommand, int maxAgents, int vcpus, int memoryMiB,
            int diskGiB, int maxRunMinutes) {
        this(name, endpoint, credentialsId, maxAgents, List.of(new InstaboxProfile("legacy", label, template,
                vcpus, memoryMiB, remoteFs, remoteFs + "/tmp", "java", initializationCommand,
                0, maxRunMinutes, 10, 300)));
        InstaboxValidation.range(diskGiB, 1, 1024, "legacy disk");
    }

    private Object readResolve() {
        if (profiles == null) {
            profiles = List.of(new InstaboxProfile("legacy", label, template, vcpus, memoryMiB,
                    remoteFs, remoteFs + "/tmp", "java", initializationCommand, 0, maxRunMinutes, 10, 300));
        }
        InstaboxValidation.validateEndpoint(endpoint);
        InstaboxValidation.required(credentialsId, "credential reference");
        InstaboxValidation.range(maxAgents, 1, 20, "agent limit");
        profiles = validateProfiles(profiles);
        label = template = remoteFs = initializationCommand = null;
        vcpus = memoryMiB = diskGiB = maxRunMinutes = 0;
        return this;
    }

    private static List<InstaboxProfile> validateProfiles(List<InstaboxProfile> values) {
        if (values == null || values.isEmpty()) throw new IllegalArgumentException("At least one profile is required");
        var names = new HashSet<String>();
        var counts = new HashMap<String, Integer>();
        for (var profile : values) {
            if (profile == null || !names.add(profile.getName())) throw new IllegalArgumentException("Duplicate or missing profile");
            profile.labelAtoms().forEach(atom -> counts.merge(atom, 1, Integer::sum));
        }
        for (var profile : values) {
            if (profile.labelAtoms().stream().noneMatch(atom -> counts.get(atom) == 1)) {
                throw new IllegalArgumentException("Each profile requires a unique label atom");
            }
        }
        return List.copyOf(values);
    }

    public String getEndpoint() { return endpoint; }
    public String getCredentialsId() { return credentialsId; }
    public int getMaxAgents() { return maxAgents; }
    public List<InstaboxProfile> getProfiles() { return profiles; }

    private InstaboxProfile selectProfile(Label requested) {
        return profiles.stream().filter(profile -> profile.matches(requested)).findFirst().orElse(null);
    }

    @Override public boolean canProvision(Label requested) { return selectProfile(requested) != null; }

    @Override public synchronized Collection<NodeProvisioner.PlannedNode> provision(Label requested, int excessWorkload) {
        InstaboxProfile profile = selectProfile(requested);
        if (profile == null || excessWorkload <= 0) return List.of();
        if (pending == null) pending = new HashMap<>();
        if (failures == null) failures = new HashMap<>();
        long now = System.currentTimeMillis();
        Failure failure = failures.get(profile.getName());
        // Never spill to another matching profile when the selected one is unavailable.
        if (failure != null && now < failure.retryAt()) return List.of();
        Jenkins jenkins = Jenkins.get();
        pending.entrySet().removeIf(entry -> jenkins.getNode(entry.getKey()) != null
                || now - entry.getValue().createdAt() > 300_000);
        List<InstaboxAgent> active = jenkins.getNodes().stream()
                .filter(node -> node instanceof InstaboxAgent agent && name.equals(agent.getCloudName()))
                .map(node -> (InstaboxAgent) node).toList();
        int slots = maxAgents - active.size() - pending.size();
        if (profile.getMaxAgents() > 0) {
            long used = active.stream().filter(agent -> profile.getName().equals(agent.getProfileName())).count()
                    + pending.values().stream().filter(value -> profile.getName().equals(value.profile())).count();
            slots = Math.min(slots, profile.getMaxAgents() - (int) used);
        }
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

    synchronized void recordFailure(String profile, InstaboxClient.ApiException error) {
        recordLaunchFailure(profile, "HTTP " + error.statusCode());
    }

    synchronized void recordLaunchFailure(String profile, String reason) {
        if (failures == null) failures = new HashMap<>();
        failures.put(profile, new Failure(System.currentTimeMillis() + 60_000,
                "Profile " + profile + ": " + reason + "; retry delayed for one minute"));
    }

    public synchronized String getProvisioningProblem() {
        return failures == null ? "" : String.join(". ", failures.values().stream().map(Failure::reason).toList());
    }

    synchronized void clearFailure(String profile) {
        if (failures != null) failures.remove(profile);
    }

    @Extension public static final class DescriptorImpl extends Descriptor<Cloud> {
        @Override public String getDisplayName() { return "InstaBox"; }
    }
}
