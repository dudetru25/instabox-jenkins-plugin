package io.jenkins.plugins.instabox;

import com.cloudbees.plugins.credentials.CredentialsProvider;
import hudson.model.Queue;
import hudson.model.Run;
import hudson.model.TaskListener;
import hudson.model.queue.CauseOfBlockage;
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
    private volatile boolean creationFinished;
    private volatile boolean creationFailed;
    private volatile boolean deletionRequested;
    private volatile String deletionOperationId;
    private volatile String failedDeletionId;
    private volatile String cleanup;
    private volatile String ownerId;
    private volatile long ownerTime;
    private volatile String diagnostic;
    private volatile boolean taskCompleted;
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

    boolean isWindows() {
        return InstaboxWindows.matches(template);
    }

    String agentDirectory() {
        return isWindows() ? InstaboxWindows.path(getRemoteFS()) : InstaboxValidation.legacyPath(getRemoteFS());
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
        checkpoint();
    }

    private void finishCreation(InstaboxClient client) throws IOException, InterruptedException {
        if (creationFailed) throw new InstaboxClient.CreationFailedException();
        if (creationOperationId == null || creationFinished) return;
        try {
            client.awaitCreation(creationOperationId, machineId, provisioningDeadline());
        } catch (InstaboxClient.CreationFailedException failure) {
            creationFailed = true;
            checkpoint();
            throw failure;
        }
        creationFinished = true;
        checkpoint();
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
                && agentDirectory().equals(profile.getRemoteFs())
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
            if (!retiring && !used) diagnostic = null;
            checkpoint();
        }
    }

    synchronized void markUsed() throws IOException {
        used = true;
        checkpoint();
    }

    synchronized void bindOwner(Run<?, ?> run, String sourceSha) throws IOException {
        if (ownerId != null) {
            if (!owns(run)) throw new IOException("InstaBox allocation already belongs to another build");
            return;
        }
        InstaboxRunAction.bind(run, getNodeName(), sourceSha);
        ownerId = run.getExternalizableId();
        ownerTime = run.getTimeInMillis();
        // A new admitted node will be persisted by addNode before the launcher starts.
        if (Jenkins.get().getNode(getNodeName()) == this) checkpoint();
    }

    private boolean owns(Run<?, ?> run) {
        return run != null && run.getExternalizableId().equals(ownerId) && run.getTimeInMillis() == ownerTime;
    }

    boolean matchesOwner(Run<?, ?> run) {
        return ownerId == null || owns(run);
    }

    synchronized void problem(String reason) throws IOException {
        if (cleanup == null && diagnostic == null) {
            diagnostic = reason;
            checkpoint();
        }
    }

    synchronized void finishTask(boolean failed) throws IOException {
        if (taskCompleted || cleanup != null) return;
        if (failed && diagnostic == null) diagnostic = "Executor task failed";
        taskCompleted = true;
        checkpoint();
    }

    private synchronized void checkpoint() throws IOException {
        save();
        if (ownerId == null) return;
        try (var ignored = ACL.as2(ACL.SYSTEM2)) {
            Run<?, ?> run = Run.fromExternalizableId(ownerId);
            // A deleted build or a job reusing its number must not receive this machine's report.
            if (!owns(run)) return;
            var reports = run.getActions(InstaboxRunAction.class).stream()
                    .filter(report -> getNodeName().equals(report.getNodeName()))
                    .toList();
            if (reports.size() != 1) throw new IOException("Missing or ambiguous InstaBox allocation report");
            reports.getFirst()
                    .update(
                            machineId,
                            creationOperationId,
                            deletionOperationId == null ? failedDeletionId : deletionOperationId,
                            diagnostic,
                            taskCompleted,
                            cleanup == null ? "PENDING" : cleanup);
        }
    }

    boolean matchesRequest(String id, InstaboxMachineConfiguration configuration) {
        return requestId != null
                && requestId.equals(id)
                && (machineConfiguration == null ? configuration == null : machineConfiguration.matches(configuration));
    }

    boolean canAcceptTask(Queue.Task task) {
        if (retiring || used) return false;
        if (requestId == null || (ownerId == null && machineConfiguration != null)) return true;
        if (!(task.getOwnerExecutable() instanceof Run<?, ?> run) || !run.isBuilding()) return false;
        var admissions = run.getActions(InstaboxBuildConfiguration.class);
        return admissions.size() == 1 && admissions.getFirst().ownsReservation(run, this);
    }

    boolean ownsTask(Queue.Task task, Queue.Executable executable) {
        if (!used) return false;
        if (ownerId == null) return requestId == null || machineConfiguration != null;
        if (executable instanceof Run<?, ?> run) return owns(run);
        return task.getOwnerExecutable() instanceof Run<?, ?> run && owns(run);
    }

    private static final CauseOfBlockage OWNER_REQUIRED = new CauseOfBlockage() {
        @Override
        public String getShortDescription() {
            return "This InstaBox agent is reserved for its admitted build";
        }
    };

    @Override
    public CauseOfBlockage canTake(Queue.BuildableItem item) {
        // Jenkins also consults this hook for flyweight tasks.
        return canAcceptTask(item.task) ? super.canTake(item) : OWNER_REQUIRED;
    }

    synchronized void requestRetirement() throws IOException {
        if (Jenkins.get().getNode(getNodeName()) != this) return;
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
            if (Jenkins.get().getNode(getNodeName()) != this) return;
            _terminate(TaskListener.NULL);
            // A report write must also be durable before freeing the slot.
            checkpoint();
            Jenkins.get().removeNode(this);
        } finally {
            lock.unlock();
        }
    }

    @Override
    protected void _terminate(TaskListener listener) throws IOException, InterruptedException {
        if (cleanup != null) return;
        if (!creationRequested) {
            cleanup = "NOT_CREATED";
            return;
        }
        reconcile(client());
    }

    /** Retry one bounded cleanup pass. The saved operation survives both timeout and controller restart. */
    void reconcile(InstaboxClient client) throws IOException, InterruptedException {
        if (!retiring || !creationRequested) throw new IOException("Missing InstaBox retirement request");
        if (cleanup != null) return;
        if (machineId == null) {
            // A matching name alone never establishes ownership. Replay the original request exactly.
            if (System.currentTimeMillis() - createdAt >= 7L * 24 * 60 * 60 * 1000) {
                throw new IOException("Idempotency window expired; unresolved ownership record retained");
            }
            rememberMachine(client.create(getMachineName(), createRequest, getNodeName()));
        }
        if (creationOperationId != null && !creationFinished && !creationFailed) {
            try {
                client.awaitCreation(creationOperationId, machineId, System.currentTimeMillis() + 30_000);
                creationFinished = true;
            } catch (InstaboxClient.CreationFailedException failed) {
                creationFailed = true;
            }
            checkpoint();
        }
        if (deletionOperationId == null) {
            var machine = client.ownedMachine(machineId, getMachineName());
            if (machine.isEmpty() && !deletionRequested) {
                if (!creationFailed) throw new IOException("Machine missing without a confirmed deletion");
                cleanup = "NOT_CREATED";
                checkpoint();
                return;
            }
            if (!deletionRequested) {
                if (isWindows() && prepared && machine.orElseThrow().ready()) stopWindows(client);
                deletionRequested = true;
                checkpoint();
            }
            // Even after a lost DELETE reply use the confirmed ID and the same idempotency key.
            deletionOperationId = client.requestDeletion(machineId, failedDeletionId);
            checkpoint();
        }
        switch (client.deletionState(deletionOperationId, machineId)) {
            case FAILED -> {
                failedDeletionId = deletionOperationId;
                deletionOperationId = null;
                deletionRequested = false;
                checkpoint();
                throw new IOException("Machine deletion failed; ownership record retained");
            }
            case PENDING -> throw new IOException("Machine deletion pending; ownership record retained");
            case SUCCEEDED -> {
                if (client.get(machineId).isPresent()) {
                    throw new IOException("Deleted machine still visible; ownership record retained");
                }
                cleanup = "DELETED";
                checkpoint();
            }
        }
    }

    private void stopWindows(InstaboxClient client) throws InterruptedException {
        try {
            client.execute(machineId, InstaboxWindows.stop(getNodeName()), 30);
        } catch (IOException error) {
            // A blocked process or locked workspace cannot veto destruction of this disposable VM.
            java.util.logging.Logger.getLogger(InstaboxAgent.class.getName())
                    .warning("Windows process cleanup incomplete on " + getNodeName() + "; deleting the owned machine");
        }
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
