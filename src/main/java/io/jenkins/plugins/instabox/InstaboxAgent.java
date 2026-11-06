package io.jenkins.plugins.instabox;

import com.cloudbees.plugins.credentials.CredentialsProvider;
import hudson.model.TaskListener;
import hudson.security.ACL;
import hudson.slaves.AbstractCloudSlave;
import java.io.IOException;
import java.util.List;
import jenkins.model.Jenkins;
import org.jenkinsci.plugins.plaincredentials.StringCredentials;

public final class InstaboxAgent extends AbstractCloudSlave {
    private final String cloudName;
    private final String endpoint;
    private final String credentialsId;
    private final String template;
    private final String initializationCommand;
    private final int vcpus;
    private final int memoryMiB;
    private final int diskGiB;
    private final int resizeDiskGiB;
    private final int maxRunMinutes;
    private final long createdAt;
    private String machineId;
    private String creationOperationId;
    private boolean creationRequested;
    private boolean retiring;
    private boolean used;
    private boolean prepared;

    InstaboxAgent(String name, InstaboxCloud cloud) throws IOException, hudson.model.Descriptor.FormException {
        super(name, cloud.getRemoteFs(), new InstaboxLauncher());
        setNodeDescription("Disposable InstaBox agent");
        setNumExecutors(1);
        setMode(Mode.EXCLUSIVE);
        setLabelString(cloud.getLabel());
        setRetentionStrategy(new InstaboxRetention());
        cloudName = cloud.name;
        endpoint = cloud.getEndpoint();
        credentialsId = cloud.getCredentialsId();
        template = cloud.getTemplate();
        initializationCommand = cloud.getInitializationCommand();
        vcpus = cloud.getVcpus();
        memoryMiB = cloud.getMemoryMiB();
        diskGiB = cloud.getDiskGiB();
        resizeDiskGiB = cloud.getResizeDiskGiB();
        maxRunMinutes = cloud.getMaxRunMinutes();
        createdAt = System.currentTimeMillis();
    }
    @Override public hudson.slaves.AbstractCloudComputer<InstaboxAgent> createComputer() {
        return new hudson.slaves.AbstractCloudComputer<>(this);
    }
    public String getCloudName() { return cloudName; }
    public synchronized String getMachineId() { return machineId; }
    public synchronized boolean isRetiring() { return retiring; }
    public synchronized boolean isUsed() { return used; }
    public long getCreatedAt() { return createdAt; }
    public int getMaxRunMinutes() { return maxRunMinutes; }
    int getResizeDiskGiB() { return resizeDiskGiB; }
    String initializationCommand() { return initializationCommand; }

    InstaboxClient client() throws IOException {
        StringCredentials credential = CredentialsProvider.lookupCredentialsInItemGroup(
                StringCredentials.class, Jenkins.get(), ACL.SYSTEM2, List.of()).stream()
                .filter(value -> credentialsId.equals(value.getId())).findFirst()
                .orElseThrow(() -> new IOException("InstaBox credential reference unavailable"));
        return new InstaboxClient(endpoint, credential.getSecret().getPlainText());
    }

    synchronized InstaboxClient.Machine ensureMachine(InstaboxClient client) throws IOException, InterruptedException {
        if (retiring) throw new IOException("Agent is retiring");
        if (machineId != null) {
            finishCreation(client);
            var machine = client.get(machineId).orElseThrow(() -> new IOException("Owned machine is absent"));
            if (!getNodeName().equals(machine.name())) throw new IOException("Machine ownership mismatch");
            return machine;
        }
        if (used) throw new IOException("Used agent has no owned machine");
        if (System.currentTimeMillis() - createdAt > 600_000) throw new IOException("Provisioning deadline expired");
        creationRequested = true;
        save(); // Durable intent precedes the idempotent provider mutation.
        try {
            var machine = client.create(getNodeName(), template, vcpus, memoryMiB, diskGiB,
                    maxRunMinutes, getNodeName());
            machineId = machine.id();
            creationOperationId = machine.creationOperationId();
            save();
            finishCreation(client);
            return machine;
        } catch (InstaboxClient.ApiException error) {
            // These responses reject creation. Transport failures and conflicts remain uncertain.
            if (machineId == null && List.of(400, 401, 403, 422).contains(error.statusCode())) {
                creationRequested = false;
                save();
            }
            throw error;
        }
    }

    private void finishCreation(InstaboxClient client) throws IOException, InterruptedException {
        if (creationOperationId == null) return;
        client.awaitCreation(creationOperationId, machineId);
        creationOperationId = null;
        save();
    }

    synchronized boolean isPrepared() { return prepared; }
    synchronized void markPrepared() throws IOException { prepared = true; save(); }

    synchronized void markUsed() throws IOException { used = true; save(); }

    @Override public synchronized void terminate() throws IOException, InterruptedException {
        retiring = true;
        save();
        var computer = toComputer();
        if (computer instanceof hudson.slaves.SlaveComputer slave) slave.setAcceptingTasks(false);
        _terminate(TaskListener.NULL);
        // Unlike the base finally block, keep the durable node if provider cleanup fails.
        Jenkins.get().removeNode(this);
    }

    @Override protected void _terminate(TaskListener listener) throws IOException, InterruptedException {
        if (!creationRequested) return;
        InstaboxClient client = client();
        if (machineId == null) {
            var found = client.findByName(getNodeName());
            if (found.isEmpty()) throw new IOException("Creation outcome unresolved; ownership record retained");
            machineId = found.get().id();
            save();
        }
        client.deleteOwned(machineId, getNodeName());
        if (client.get(machineId).isPresent()) throw new IOException("Machine deletion pending; ownership record retained");
    }

    @hudson.Extension public static final class DescriptorImpl extends hudson.model.Slave.SlaveDescriptor {
        @Override public String getDisplayName() { return "InstaBox agent"; }
        @Override public boolean isInstantiable() { return false; }
    }
}
