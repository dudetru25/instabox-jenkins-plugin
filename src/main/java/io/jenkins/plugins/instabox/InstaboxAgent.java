package io.jenkins.plugins.instabox;

import com.cloudbees.plugins.credentials.CredentialsProvider;
import hudson.model.Node;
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
    private final int resizeDiskGiB;
    private final int maxRunMinutes;
    private final long createdAt;
    private final String profileName;
    private final String tempDirectory;
    private final String javaExecutable;
    private final int provisioningTimeoutMinutes;
    private final int bootstrapTimeoutSeconds;
    private final String createRequest;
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
    private transient volatile boolean launchCanceled;
    private volatile boolean used;
    private volatile boolean prepared;
    private volatile long connectedAt;
    private volatile long nextLaunchAt;
    private transient ReentrantLock providerLock;

    InstaboxAgent(String name, InstaboxCloud cloud, InstaboxProfile profile)
            throws IOException, hudson.model.Descriptor.FormException {
        this(name, cloud, profile, null);
    }

    InstaboxAgent(String name, InstaboxCloud cloud, InstaboxProfile profile, InstaboxBuildConfiguration admission)
            throws IOException, hudson.model.Descriptor.FormException {
        super(name, profile.getRemoteFs(), new InstaboxLauncher());
        profile.requireNativeAgent();
        if (profile.isMacPerMinute()
                && (admission == null
                        || admission.getProfileLabel() == null
                        || admission.machineConfiguration() != null)) {
            throw new IllegalArgumentException("Mac agents require a reservation by profile label");
        }
        requestId = admission == null ? null : admission.requestId();
        machineName = admission == null ? name : admission.machineName();
        machineConfiguration = admission == null ? null : admission.machineConfiguration();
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
        vcpus = machineConfiguration == null ? profile.getVcpus() : machineConfiguration.getVcpus();
        memoryMiB = machineConfiguration == null ? profile.getMemoryMiB() : machineConfiguration.getMemoryMiB();
        resizeDiskGiB = machineConfiguration == null ? profile.getResizeDiskGiB() : machineConfiguration.getDiskGiB();
        maxRunMinutes = profile.getMaxRunMinutes();
        profileName = profile.getName();
        tempDirectory = profile.getTempDirectory();
        javaExecutable = profile.getJavaExecutable();
        provisioningTimeoutMinutes = profile.getProvisioningTimeoutMinutes();
        bootstrapTimeoutSeconds = profile.getBootstrapTimeoutSeconds();
        createRequest = machineConfiguration == null
                ? InstaboxClient.createRequest(
                        machineName, template, vcpus, memoryMiB, maxRunMinutes, provisioningTimeoutMinutes * 60)
                : InstaboxClient.snapshotCreateRequest(
                        machineName, machineConfiguration, maxRunMinutes, provisioningTimeoutMinutes * 60);
        createdAt = System.currentTimeMillis();
    }

    @Override
    protected Object readResolve() {
        super.readResolve();
        // Never infer ownership or reconstruct the bytes of a potentially in-flight request.
        InstaboxValidation.required(profileName, "saved agent profile");
        InstaboxValidation.required(machineName, "saved machine name");
        InstaboxValidation.required(createRequest, "saved creation request");
        if (requestId == null) {
            if (machineConfiguration != null || getLabelString().isBlank())
                throw new IllegalArgumentException("Missing saved admission request");
        } else {
            InstaboxValidation.required(requestId, "saved admission request");
            InstaboxValidation.required(ownerId, "saved allocation owner");
            if (ownerTime <= 0) throw new IllegalArgumentException("Missing saved build timestamp");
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
        return machineName;
    }

    public String getMachineId() {
        return machineId;
    }

    public boolean isRetiring() {
        return retiring;
    }

    /** A provider reply can arrive after Jenkins has started retirement. */
    void checkNotRetiring() throws IOException {
        if (retiring) throw new IOException("Agent is retiring");
    }

    boolean launchCanceled() {
        return launchCanceled;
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

    /** Jenkins counts idle time from the start of the connection attempt, which includes the machine boot. */
    boolean idleExpired(long idleStart, long now) {
        return now - Math.max(idleStart, connectedAt) > 60_000;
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

    boolean isMac() {
        return InstaboxProfile.macTemplate(template);
    }

    boolean isWindows() {
        return InstaboxWindows.matches(template);
    }

    String agentDirectory() {
        return isWindows() ? InstaboxWindows.path(getRemoteFS()) : InstaboxValidation.validatePath(getRemoteFS());
    }

    /** Node.save() can return without writing for a plan Jenkins has not registered. */
    private Node registeredNode() throws IOException {
        Node current = Jenkins.get().getNode(getNodeName());
        if (current != this) throw new IOException("InstaBox agent is no longer registered");
        return current;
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
            checkNotRetiring();
            Node registered = registeredNode();
            if (connectedAt == 0 && System.currentTimeMillis() >= provisioningDeadline()) {
                throw new IOException("Provisioning deadline expired");
            }
            if (machineId != null) {
                finishCreation(client);
                var machine = client.get(machineId).orElseThrow(() -> new IOException("Owned machine is absent"));
                if (!getMachineName().equals(machine.name())) throw new IOException("Machine ownership mismatch");
                checkNotRetiring();
                return machine;
            }
            if (used) throw new IOException("Used agent has no owned machine");
            boolean replay = creationRequested;
            creationRequested = true;
            registered.save(); // Durable request and identity precede the provider mutation.
            InstaboxClient.Machine machine;
            try {
                machine = client.create(getMachineName(), createRequest, getNodeName());
                rememberMachine(machine);
            } catch (InstaboxClient.ApiException error) {
                boolean rejected = List.of(400, 401, 402, 403, 422).contains(error.statusCode());
                // A refusal cannot resolve a previous ambiguous attempt (for example, a revoked key).
                if (!replay && (rejected || error.capacityRefused())) {
                    creationRequested = false;
                    registeredNode().save();
                }
                // A rejected replay can defer launch before the launcher reports the failure.
                if (rejected && !launchCanceled) {
                    var cloud = Jenkins.get().getCloud(cloudName);
                    if (cloud instanceof InstaboxCloud instabox) {
                        instabox.recordLaunchFailure(profileName, "HTTP " + error.statusCode());
                    }
                }
                throw error;
            }
            finishCreation(client);
            checkNotRetiring();
            return machine;
        } finally {
            lock.unlock();
        }
    }

    private synchronized void rememberMachine(InstaboxClient.Machine machine) throws IOException {
        machineId = machine.id();
        creationOperationId = machine.creationOperationId();
        checkpoint();
    }

    private void finishCreation(InstaboxClient client) throws IOException, InterruptedException {
        awaitCreation(client, provisioningDeadline());
        if (creationFailed) throw new InstaboxClient.CreationFailedException();
    }

    /** Launch and retirement must observe the same creation outcome, even after a restart. */
    private void awaitCreation(InstaboxClient client, long deadline) throws IOException, InterruptedException {
        if (creationOperationId == null) throw new IOException("Missing saved creation operation");
        if (creationFinished || creationFailed) return;
        try {
            client.awaitCreation(creationOperationId, machineId, deadline);
            creationFinished = true;
        } catch (InstaboxClient.CreationFailedException failure) {
            creationFailed = true;
        }
        checkpoint();
    }

    boolean deferLaunchFailure(IOException error) throws IOException {
        if (!retiring
                && !used
                && (creationRequested || error instanceof InstaboxClient.ApiException api && api.capacityRefused())
                && !(error instanceof InstaboxClient.CreationFailedException)
                && System.currentTimeMillis() < provisioningDeadline()) {
            nextLaunchAt = System.currentTimeMillis() + 60_000;
            registeredNode().save();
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
        checkNotRetiring();
        prepared = true;
        registeredNode().save();
    }

    synchronized void markConnected() throws IOException {
        checkNotRetiring();
        if (used) return;
        if (connectedAt == 0) connectedAt = System.currentTimeMillis();
        diagnostic = null;
        checkpoint();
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

    boolean owns(Run<?, ?> run) {
        return run != null && run.getExternalizableId().equals(ownerId) && run.getTimeInMillis() == ownerTime;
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
        registeredNode().save();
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
        if (requestId == null) return true;
        if (!(task.getOwnerExecutable() instanceof Run<?, ?> run) || !run.isBuilding()) return false;
        var admissions = run.getActions(InstaboxBuildConfiguration.class);
        return admissions.size() == 1 && admissions.getFirst().ownsReservation(run, this);
    }

    boolean ownsTask(Queue.Task task, Queue.Executable executable) {
        if (!used) return false;
        if (ownerId == null) return requestId == null;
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
        // Do not race a completed retirement's removeNode with another config.xml write.
        if (cleanup != null || Jenkins.get().getNode(getNodeName()) != this) return;
        // Remember the first retirement. A canceled launch can return after its provisioning deadline.
        if (!retiring) launchCanceled = System.currentTimeMillis() < provisioningDeadline();
        retiring = true;
        var computer = toComputer();
        if (computer instanceof hudson.slaves.SlaveComputer slave) slave.setAcceptingTasks(false);
        registeredNode().save();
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
            if (Jenkins.get().getCloud(cloudName) instanceof InstaboxCloud cloud) cloud.releasePending(getNodeName());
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
        // A concurrent terminate must not remove the node during the final checkpoint.
        ReentrantLock lock = providerLock();
        lock.lockInterruptibly();
        try {
            reconcileLocked(client);
        } finally {
            lock.unlock();
        }
    }

    private void reconcileLocked(InstaboxClient client) throws IOException, InterruptedException {
        if (!retiring || !creationRequested) throw new IOException("Missing InstaBox retirement request");
        if (cleanup != null) return;
        if (machineId == null) {
            // A matching name alone never establishes ownership. Replay the original request exactly.
            if (System.currentTimeMillis() - createdAt >= 7L * 24 * 60 * 60 * 1000) {
                throw new IOException("Idempotency window expired; unresolved ownership record retained");
            }
            rememberMachine(client.create(getMachineName(), createRequest, getNodeName()));
        }
        awaitCreation(client, System.currentTimeMillis() + 30_000);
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
