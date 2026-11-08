package io.jenkins.plugins.instabox;

import com.cloudbees.plugins.credentials.CredentialsProvider;
import hudson.model.TaskListener;
import hudson.security.ACL;
import hudson.slaves.AbstractCloudSlave;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;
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
    private final String configuredRequestId;
    private final InstaboxMachineConfiguration requestedConfiguration;
    private String machineId;
    private String creationOperationId;
    private boolean creationRequested;
    private volatile boolean retiring;
    private boolean used;
    private boolean prepared;
    private transient ReentrantLock providerLock;

    InstaboxAgent(String name, InstaboxCloud cloud) throws IOException, hudson.model.Descriptor.FormException {
        this(name, cloud, null, null);
    }

    InstaboxAgent(String name, InstaboxCloud cloud, String requestId, InstaboxMachineConfiguration configuration)
            throws IOException, hudson.model.Descriptor.FormException {
        super(name, cloud.getRemoteFs(), new InstaboxLauncher());
        setNodeDescription("Disposable InstaBox agent");
        setNumExecutors(1);
        setMode(Mode.EXCLUSIVE);
        // A configured request is eligible only through its unique native node label.
        setLabelString(configuration == null ? cloud.getLabel() : "");
        setRetentionStrategy(new InstaboxRetention());
        cloudName = cloud.name;
        endpoint = cloud.getEndpoint();
        credentialsId = cloud.getCredentialsId();
        template = cloud.getTemplate();
        initializationCommand = cloud.getInitializationCommand();
        vcpus = configuration == null ? cloud.getVcpus() : configuration.getVcpus();
        memoryMiB = configuration == null ? cloud.getMemoryMiB() : configuration.getMemoryMiB();
        diskGiB = cloud.getDiskGiB();
        resizeDiskGiB = configuration == null ? cloud.getResizeDiskGiB() : configuration.getDiskGiB();
        maxRunMinutes = cloud.getMaxRunMinutes();
        createdAt = System.currentTimeMillis();
        configuredRequestId = requestId;
        requestedConfiguration = configuration;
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

    boolean matchesRequest(String requestId, InstaboxMachineConfiguration configuration) {
        return requestId.equals(configuredRequestId) && configuration.matches(requestedConfiguration);
    }

    InstaboxClient client() throws IOException {
        StringCredentials credential = CredentialsProvider.lookupCredentialsInItemGroup(
                StringCredentials.class, Jenkins.get(), ACL.SYSTEM2, List.of()).stream()
                .filter(value -> credentialsId.equals(value.getId())).findFirst()
                .orElseThrow(() -> new IOException("InstaBox credential reference unavailable"));
        return new InstaboxClient(endpoint, credential.getSecret().getPlainText());
    }

    private synchronized ReentrantLock providerLock() {
        if (providerLock == null) providerLock = new ReentrantLock();
        return providerLock;
    }

    InstaboxClient.Machine ensureMachine(InstaboxClient client) throws IOException, InterruptedException {
        var lock = providerLock();
        lock.lockInterruptibly();
        try {
            if (retiring) throw new IOException("Agent is retiring");
            if (machineId != null) {
                finishCreation(client);
                var machine = client.get(machineId).orElseThrow(() -> new IOException("Owned machine is absent"));
                if (!getNodeName().equals(machine.name())) throw new IOException("Machine ownership mismatch");
                if (retiring) throw new IOException("Agent is retiring");
                return machine;
            }
            if (isUsed()) throw new IOException("Used agent has no owned machine");
            if (System.currentTimeMillis() - createdAt > 600_000) throw new IOException("Provisioning deadline expired");
            boolean replay;
            synchronized (this) {
                replay = creationRequested;
                creationRequested = true;
                save(); // Durable intent precedes the idempotent provider mutation.
            }
            try {
                var machine = requestMachine(client);
                rememberMachine(machine);
                finishCreation(client);
                if (retiring) throw new IOException("Agent is retiring");
                return machine;
            } catch (InstaboxClient.ApiException error) {
                // A rejection cannot resolve an earlier request whose response was lost.
                synchronized (this) {
                    if (!replay && machineId == null && List.of(400, 401, 403, 422).contains(error.statusCode())) {
                        creationRequested = false;
                        save();
                    }
                }
                throw error;
            }
        } finally {
            lock.unlock();
        }
    }

    private synchronized void rememberMachine(InstaboxClient.Machine machine) throws IOException {
        machineId = machine.id();
        creationOperationId = machine.creationOperationId();
        save();
    }

    private void finishCreation(InstaboxClient client) throws IOException, InterruptedException {
        if (creationOperationId == null) return;
        client.awaitCreation(creationOperationId, machineId);
        synchronized (this) {
            creationOperationId = null;
            save();
        }
    }

    private InstaboxClient.Machine requestMachine(InstaboxClient client) throws IOException, InterruptedException {
        return requestedConfiguration == null
                ? client.create(getNodeName(), template, vcpus, memoryMiB, diskGiB, maxRunMinutes, getNodeName())
                : client.createFromSnapshot(getNodeName(), requestedConfiguration, maxRunMinutes, getNodeName());
    }

    synchronized boolean isPrepared() { return prepared; }
    synchronized void markPrepared() throws IOException { prepared = true; save(); }

    synchronized void markUsed() throws IOException { used = true; save(); }

    synchronized void requestRetirement() throws IOException {
        retiring = true;
        var computer = toComputer();
        if (computer instanceof hudson.slaves.SlaveComputer slave) slave.setAcceptingTasks(false);
        save();
    }

    @Override public void terminate() throws IOException, InterruptedException {
        requestRetirement();
        var lock = providerLock();
        lock.lockInterruptibly();
        try {
            _terminate(TaskListener.NULL);
            // Unlike the base finally block, keep the durable node if provider cleanup fails.
            Jenkins.get().removeNode(this);
        } finally {
            lock.unlock();
        }
    }

    @Override protected void _terminate(TaskListener listener) throws IOException, InterruptedException {
        if (!creationRequested) return;
        InstaboxClient client = client();
        if (machineId == null) {
            if (System.currentTimeMillis() - createdAt >= 7L * 24 * 60 * 60 * 1000) {
                throw new IOException("Creation idempotency window expired; ownership record retained");
            }
            // Replay retrieves the original operation even when machine listings lag creation.
            var machine = requestMachine(client);
            rememberMachine(machine);
        }
        if (creationOperationId != null) {
            try { client.awaitCreation(creationOperationId, machineId); }
            catch (InstaboxClient.CreationFailedException failed) {
                // A terminal failed operation cannot create a machine after deletion checks.
            }
            synchronized (this) {
                creationOperationId = null;
                save();
            }
        }
        client.deleteOwned(machineId, getNodeName());
        if (client.get(machineId).isPresent()) throw new IOException("Machine deletion pending; ownership record retained");
    }

    @hudson.Extension public static final class DescriptorImpl extends hudson.model.Slave.SlaveDescriptor {
        @Override public String getDisplayName() { return "InstaBox agent"; }
        @Override public boolean isInstantiable() { return false; }
    }
}
