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
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import jenkins.model.Jenkins;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;

/** A bounded cloud whose agents each execute one build. */
public final class InstaboxCloud extends Cloud {
    private final String endpoint;
    private final String credentialsId;
    private final String label;
    private final String template;
    private final String remoteFs;
    private final String initializationCommand;
    private final int maxAgents;
    private final int vcpus;
    private final int memoryMiB;
    private final int diskGiB;
    private final int maxRunMinutes;
    private int resizeDiskGiB;
    private transient Map<String, Long> pending;

    @DataBoundConstructor
    public InstaboxCloud(String name, String endpoint, String credentialsId, String label, String template,
            String remoteFs, String initializationCommand, int maxAgents, int vcpus, int memoryMiB,
            int diskGiB, int maxRunMinutes) {
        super(required(name, "name"));
        this.endpoint = required(endpoint, "API endpoint");
        InstaboxClient.validateEndpoint(this.endpoint);
        this.credentialsId = required(credentialsId, "credential reference");
        this.label = required(label, "label");
        if (!label.matches("[A-Za-z0-9_.-]+")) throw new IllegalArgumentException("Use one label atom");
        this.template = required(template, "template");
        InstaboxClient.requireTemplate(this.template);
        this.remoteFs = required(remoteFs, "remote directory");
        if (!remoteFs.matches("/data/[A-Za-z0-9_./-]+") || remoteFs.contains("..") || remoteFs.equals("/")) {
            throw new IllegalArgumentException("Use an absolute dedicated remote directory");
        }
        this.initializationCommand = required(initializationCommand, "initialization command");
        this.maxAgents = range(maxAgents, 1, 20, "agent limit");
        this.vcpus = range(vcpus, 1, 32, "CPU count");
        this.memoryMiB = range(memoryMiB, 1024, 65536, "memory");
        this.diskGiB = range(diskGiB, 1, 1024, "disk");
        this.maxRunMinutes = range(maxRunMinutes, 5, 120, "runtime limit");
    }

    private static String required(String value, String name) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Missing " + name);
        return value.trim();
    }
    private static int range(int value, int min, int max, String name) {
        if (value < min || value > max) throw new IllegalArgumentException("Invalid " + name);
        return value;
    }
    public String getEndpoint() { return endpoint; }
    public String getCredentialsId() { return credentialsId; }
    public String getLabel() { return label; }
    public String getTemplate() { return template; }
    public String getRemoteFs() { return remoteFs; }
    public String getInitializationCommand() { return initializationCommand; }
    public int getMaxAgents() { return maxAgents; }
    public int getVcpus() { return vcpus; }
    public int getMemoryMiB() { return memoryMiB; }
    public int getDiskGiB() { return diskGiB; }
    public int getResizeDiskGiB() { return resizeDiskGiB; }
    @DataBoundSetter public void setResizeDiskGiB(int value) {
        resizeDiskGiB = value == 0 ? 0 : range(value, diskGiB + 1, 1024, "resized disk");
    }
    public int getMaxRunMinutes() { return maxRunMinutes; }

    @Override public boolean canProvision(Label requested) {
        return requested != null && requested.matches(Label.parse(label));
    }

    @Override public synchronized Collection<NodeProvisioner.PlannedNode> provision(Label requested, int excessWorkload) {
        if (!canProvision(requested) || excessWorkload <= 0) return List.of();
        Jenkins jenkins = Jenkins.get();
        int count = Math.min(excessWorkload, availableCapacity(jenkins));
        List<NodeProvisioner.PlannedNode> result = new ArrayList<>();
        for (int index = 0; index < count; index++) {
            String nodeName = "instabox-" + UUID.randomUUID();
            try {
                InstaboxAgent agent = new InstaboxAgent(nodeName, this);
                pending.put(nodeName, System.currentTimeMillis());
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
        Jenkins jenkins = Jenkins.get();
        jenkins.checkPermission(Jenkins.ADMINISTER);
        if (requestId == null || !requestId.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,127}")) {
            throw new IllegalArgumentException("A durable admission request ID is required");
        }
        InstaboxMachineConfiguration machine = InstaboxMachineConfiguration.fromMap(configuration);
        String nodeName = configuredNodeName(name, requestId);
        var existing = jenkins.getNode(nodeName);
        if (existing != null) {
            if (!(existing instanceof InstaboxAgent agent) || !name.equals(agent.getCloudName())
                    || !agent.matchesRequest(requestId, machine)) {
                throw new IllegalArgumentException("Admission request conflicts with its persisted machine configuration");
            }
            if (agent.isRetiring() || agent.isUsed()) throw new IOException("Admission request agent is already used or retiring");
            return nodeName;
        }
        validateConfiguration(machine);
        if (availableCapacity(jenkins) == 0) throw new CapacityUnavailableException();
        jenkins.addNode(new InstaboxAgent(nodeName, this, requestId, machine));
        return nodeName;
    }

    static String configuredNodeName(String cloudName, String requestId) {
        return "instabox-" + UUID.nameUUIDFromBytes((cloudName + ":" + requestId)
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    void validateConfiguration(InstaboxMachineConfiguration machine) {
        if (machine.getVcpus() > vcpus || machine.getMemoryMiB() > memoryMiB
                || machine.getDiskGiB() > Math.max(diskGiB, resizeDiskGiB)) {
            throw new IllegalArgumentException("Machine configuration exceeds the cloud CPU, memory or storage ceiling");
        }
    }

    public static final class CapacityUnavailableException extends IOException {
        CapacityUnavailableException() { super("Cloud agent limit reached; defer the unallocated request"); }
    }

    private int availableCapacity(Jenkins jenkins) {
        if (pending == null) pending = new HashMap<>();
        long now = System.currentTimeMillis();
        // Pending futures have made no provider mutation. Persisted nodes own all external work.
        pending.entrySet().removeIf(entry -> jenkins.getNode(entry.getKey()) != null || now - entry.getValue() > 300_000);
        long active = jenkins.getNodes().stream().filter(node -> node instanceof InstaboxAgent agent
                && name.equals(agent.getCloudName())).count();
        return Math.max(0, maxAgents - (int) active - pending.size());
    }

    @Extension public static final class DescriptorImpl extends Descriptor<Cloud> {
        @Override public String getDisplayName() { return "InstaBox"; }
    }
}
