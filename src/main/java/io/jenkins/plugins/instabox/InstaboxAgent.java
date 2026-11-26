package io.jenkins.plugins.instabox;

import com.cloudbees.plugins.credentials.CredentialsProvider;
import hudson.Extension;
import hudson.model.Node;
import hudson.model.Queue;
import hudson.model.Run;
import hudson.model.TaskListener;
import hudson.model.queue.CauseOfBlockage;
import hudson.model.queue.QueueTaskDispatcher;
import hudson.security.ACL;
import hudson.slaves.AbstractCloudSlave;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;
import jenkins.model.Jenkins;
import org.jenkinsci.plugins.plaincredentials.StringCredentials;

public final class InstaboxAgent extends AbstractCloudSlave {
    private static final long serialVersionUID = 1L;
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
    private String profileName;
    private String tempDirectory;
    private String javaExecutable;
    private int provisioningTimeoutMinutes;
    private int bootstrapTimeoutSeconds;
    private String createRequest;
    private final String requestId;
    private final String machineName;
    private final InstaboxMachineConfiguration machineConfiguration;
    private volatile String machineId;
    private volatile String creationOperationId;
    private volatile boolean creationRequested;
    private volatile boolean retiring;
    private volatile boolean used;
    private volatile boolean prepared;
    private volatile long connectedAt;
    private volatile long nextLaunchAt;
    private transient ReentrantLock providerLock;

    InstaboxAgent(String name, InstaboxCloud cloud) throws IOException, hudson.model.Descriptor.FormException {
        this(name, cloud, cloud.getProfiles().getFirst());
    }

    InstaboxAgent(String name, InstaboxCloud cloud, InstaboxProfile profile)
            throws IOException, hudson.model.Descriptor.FormException {
        this(name, cloud, profile, null, null, name);
    }

    InstaboxAgent(
            String name,
            InstaboxCloud cloud,
            InstaboxProfile profile,
            String requestId,
            InstaboxMachineConfiguration configuration,
            String machineName)
            throws IOException, hudson.model.Descriptor.FormException {
        super(name, profile.getRemoteFs(), new InstaboxLauncher());
        this.requestId = requestId;
        this.machineName = machineName;
        machineConfiguration = configuration;
        setNodeDescription("Disposable InstaBox agent: " + profile.getName());
        setNumExecutors(1);
        setMode(Mode.EXCLUSIVE);
        setLabelString(requestId == null ? profile.getLabels() : "");
        setRetentionStrategy(new InstaboxRetention());
        cloudName = cloud.name;
        endpoint = cloud.getEndpoint();
        credentialsId = cloud.getCredentialsId();
        template = profile.getTemplate();
        initializationCommand = profile.getInitializationCommand();
        vcpus = configuration == null ? profile.getVcpus() : configuration.getVcpus();
        memoryMiB = configuration == null ? profile.getMemoryMiB() : configuration.getMemoryMiB();
        diskGiB = 0;
        resizeDiskGiB = configuration == null ? profile.getResizeDiskGiB() : configuration.getDiskGiB();
        maxRunMinutes = profile.getMaxRunMinutes();
        profileName = profile.getName();
        tempDirectory = profile.getTempDirectory();
        javaExecutable = profile.getJavaExecutable();
        provisioningTimeoutMinutes = profile.getProvisioningTimeoutMinutes();
        bootstrapTimeoutSeconds = profile.getBootstrapTimeoutSeconds();
        createRequest = configuration == null
                ? InstaboxClient.createRequest(
                        machineName, template, vcpus, memoryMiB, maxRunMinutes, provisioningTimeoutMinutes * 60)
                : InstaboxClient.snapshotCreateRequest(
                        machineName, configuration, maxRunMinutes, provisioningTimeoutMinutes * 60);
        createdAt = System.currentTimeMillis();
    }

    @Override
    protected Object readResolve() {
        super.readResolve();
        if (profileName == null) {
            profileName = "legacy";
            tempDirectory = InstaboxValidation.legacyPath(getRemoteFS()) + "/tmp";
            javaExecutable = "java";
            provisioningTimeoutMinutes = 10;
            bootstrapTimeoutSeconds = 300;
            connectedAt = used ? createdAt : 0;
            // The old client body must survive upgrades for requests whose outcome is uncertain.
            createRequest = creationRequested
                    ? InstaboxClient.legacyCreateRequest(
                            getNodeName(), template, vcpus, memoryMiB, diskGiB, maxRunMinutes)
                    : InstaboxClient.createRequest(getNodeName(), template, vcpus, memoryMiB, maxRunMinutes, 600);
        }
        return this;
    }

    @Override
    public hudson.slaves.AbstractCloudComputer<InstaboxAgent> createComputer() {
        return new hudson.slaves.AbstractCloudComputer<>(this);
    }

    public String getCloudName() {
        return cloudName;
    }

    public String getProfileName() {
        return profileName;
    }

    String getMachineName() {
        // Older node records used their Jenkins node name as the persisted provider name.
        return machineName == null ? getNodeName() : machineName;
    }

    public String getMachineId() {
        return machineId;
    }

    public boolean isRetiring() {
        return retiring;
    }

    public boolean isUsed() {
        return used;
    }

    public long getCreatedAt() {
        return createdAt;
    }

    public int getMaxRunMinutes() {
        return maxRunMinutes;
    }

    long provisioningDeadline() {
        return createdAt + provisioningTimeoutMinutes * 60_000L;
    }

    boolean canRetryLaunch() {
        return !retiring && !used && System.currentTimeMillis() >= nextLaunchAt;
    }

    boolean runtimeExpired(long now) {
        return connectedAt > 0 && now - connectedAt >= maxRunMinutes * 60_000L;
    }

    int bootstrapTimeoutSeconds() {
        return bootstrapTimeoutSeconds;
    }

    int getResizeDiskGiB() {
        return resizeDiskGiB;
    }

    String initializationCommand() {
        return initializationCommand;
    }

    String tempDirectory() {
        return tempDirectory;
    }

    String javaExecutable() {
        return javaExecutable;
    }

    private synchronized ReentrantLock providerLock() {
        if (providerLock == null) providerLock = new ReentrantLock();
        return providerLock;
    }

    InstaboxClient client() throws IOException {
        StringCredentials credential =
                CredentialsProvider.lookupCredentialsInItemGroup(
                                StringCredentials.class, Jenkins.get(), ACL.SYSTEM2, List.of())
                        .stream()
                        .filter(value -> credentialsId.equals(value.getId()))
                        .findFirst()
                        .orElseThrow(() -> new IOException("InstaBox credential reference unavailable"));
        return new InstaboxClient(endpoint, credential.getSecret().getPlainText());
    }

    InstaboxClient.Machine ensureMachine(InstaboxClient client) throws IOException, InterruptedException {
        ReentrantLock lock = providerLock();
        lock.lockInterruptibly();
        try {
            if (retiring) throw new IOException("Agent is retiring");
            if (connectedAt == 0 && System.currentTimeMillis() >= provisioningDeadline()) {
                throw new IOException("Provisioning deadline expired");
            }
            if (machineId != null) {
                finishCreation(client);
                var machine = client.get(machineId).orElseThrow(() -> new IOException("Owned machine is absent"));
                if (!getMachineName().equals(machine.name())) throw new IOException("Machine ownership mismatch");
                if (retiring) throw new IOException("Agent is retiring");
                return machine;
            }
            if (used) throw new IOException("Used agent has no owned machine");
            boolean replay = creationRequested;
            creationRequested = true;
            save(); // Durable request and identity precede the provider mutation.
            InstaboxClient.Machine machine;
            try {
                machine = client.create(getMachineName(), createRequest, getNodeName());
                rememberMachine(machine);
            } catch (InstaboxClient.ApiException error) {
                if (List.of(400, 401, 403, 422).contains(error.statusCode())) {
                    // A rejection cannot resolve a previous ambiguous attempt (for example, a revoked key).
                    if (!replay) {
                        creationRequested = false;
                        save();
                    }
                    var cloud = Jenkins.get().getCloud(cloudName);
                    if (cloud instanceof InstaboxCloud instabox) instabox.recordFailure(profileName, error);
                }
                throw error;
            }
            finishCreation(client);
            if (retiring) throw new IOException("Agent is retiring");
            return machine;
        } finally {
            lock.unlock();
        }
    }

    private void rememberMachine(InstaboxClient.Machine machine) throws IOException {
        machineId = machine.id();
        creationOperationId = machine.creationOperationId();
        save();
    }

    private void finishCreation(InstaboxClient client) throws IOException, InterruptedException {
        if (creationOperationId == null) return;
        client.awaitCreation(creationOperationId, machineId, provisioningDeadline());
        creationOperationId = null;
        save();
    }

    boolean deferLaunchFailure(IOException error) throws IOException {
        if (!retiring
                && !used
                && creationRequested
                && !(error instanceof InstaboxClient.CreationFailedException)
                && System.currentTimeMillis() < provisioningDeadline()) {
            nextLaunchAt = System.currentTimeMillis() + 60_000;
            save();
            return true;
        }
        return false;
    }

    boolean isPrepared() {
        return prepared;
    }

    boolean matchesLaunchSettings(InstaboxProfile profile) {
        return profileName.equals(profile.getName())
                && template.equals(profile.getTemplate())
                && (machineConfiguration != null
                        || (vcpus == profile.getVcpus()
                                && memoryMiB == profile.getMemoryMiB()
                                && resizeDiskGiB == profile.getResizeDiskGiB()))
                && InstaboxValidation.legacyPath(getRemoteFS()).equals(profile.getRemoteFs())
                && tempDirectory.equals(profile.getTempDirectory())
                && javaExecutable.equals(profile.getJavaExecutable())
                && initializationCommand.equals(profile.getInitializationCommand())
                && provisioningTimeoutMinutes == profile.getProvisioningTimeoutMinutes()
                && bootstrapTimeoutSeconds == profile.getBootstrapTimeoutSeconds();
    }

    synchronized void markPrepared() throws IOException {
        prepared = true;
        save();
    }

    synchronized void markConnected() throws IOException {
        if (connectedAt == 0) {
            connectedAt = System.currentTimeMillis();
            save();
        }
    }

    synchronized void markUsed() throws IOException {
        used = true;
        save();
    }

    boolean matchesRequest(String id, InstaboxMachineConfiguration configuration) {
        return requestId != null
                && requestId.equals(id)
                && (machineConfiguration == null ? configuration == null : machineConfiguration.matches(configuration));
    }

    boolean canAcceptTask(Queue.Task task) {
        if (requestId == null || machineConfiguration != null) return true;
        if (!(task.getOwnerExecutable() instanceof Run<?, ?> run) || !run.isBuilding()) return false;
        var admissions = run.getActions(InstaboxBuildConfiguration.class);
        return admissions.size() == 1 && admissions.getFirst().ownsReservation(run, this);
    }

    @Extension
    public static final class ReservationDispatcher extends QueueTaskDispatcher {
        private static final CauseOfBlockage OWNER_REQUIRED = new CauseOfBlockage() {
            @Override
            public String getShortDescription() {
                return "This InstaBox agent is reserved for its admitted build";
            }
        };

        @Override
        public CauseOfBlockage canTake(Node node, Queue.BuildableItem item) {
            return node instanceof InstaboxAgent agent && !agent.canAcceptTask(item.task) ? OWNER_REQUIRED : null;
        }
    }

    synchronized void requestRetirement() throws IOException {
        retiring = true;
        var computer = toComputer();
        if (computer instanceof hudson.slaves.SlaveComputer slave) slave.setAcceptingTasks(false);
        save();
    }

    @Override
    public void terminate() throws IOException, InterruptedException {
        requestRetirement();
        ReentrantLock lock = providerLock();
        lock.lockInterruptibly();
        try {
            save();
            _terminate(TaskListener.NULL);
            // Keep the durable node if cleanup fails. No network wait holds the node monitor.
            Jenkins.get().removeNode(this);
        } finally {
            lock.unlock();
        }
    }

    @Override
    protected void _terminate(TaskListener listener) throws IOException, InterruptedException {
        if (!creationRequested) return;
        InstaboxClient client = client();
        if (machineId == null) {
            var found = client.findByName(getMachineName());
            if (found.isPresent()) {
                machineId = found.get().id();
                save();
            } else {
                // Reconcile the original request even after cancellation. Never issue a new identity.
                if (System.currentTimeMillis() - createdAt >= 7L * 24 * 60 * 60 * 1000) {
                    throw new IOException("Idempotency window expired; unresolved ownership record retained");
                }
                rememberMachine(client.create(getMachineName(), createRequest, getNodeName()));
            }
        }
        if (creationOperationId != null) {
            // An early 404 cannot prove absence while the provider can still create the machine.
            try {
                client.awaitCreation(
                        creationOperationId,
                        machineId,
                        System.currentTimeMillis() + provisioningTimeoutMinutes * 60_000L);
            } catch (InstaboxClient.CreationFailedException failed) {
                // A terminal failed operation cannot create a later machine. Delete any remaining owned record.
            }
            creationOperationId = null;
            save();
        }
        client.deleteOwned(machineId, getMachineName());
        if (client.get(machineId).isPresent())
            throw new IOException("Machine deletion pending; ownership record retained");
    }

    @hudson.Extension
    public static final class DescriptorImpl extends hudson.model.Slave.SlaveDescriptor {
        @Override
        public String getDisplayName() {
            return "InstaBox agent";
        }

        @Override
        public boolean isInstantiable() {
            return false;
        }
    }
}
