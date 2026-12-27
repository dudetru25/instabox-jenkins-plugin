package io.jenkins.plugins.instabox;

import hudson.model.InvisibleAction;
import hudson.model.Result;
import hudson.model.Run;
import java.io.IOException;
import java.util.Objects;
import jenkins.model.RunAction2;
import org.kohsuke.stapler.export.Exported;
import org.kohsuke.stapler.export.ExportedBean;

/** One durable, read-only report per allocation. Only Jenkins can supply the final build result. */
@ExportedBean
public final class InstaboxRunAction extends InvisibleAction implements RunAction2 {
    private final String buildId;
    private final String nodeName;
    private final String sourceSha;
    private volatile String machineId;
    private volatile String creationOperationId;
    private volatile String deletionOperationId;
    private volatile String diagnostic;
    private volatile String cleanup = "PENDING";
    private volatile boolean taskCompleted;
    private transient volatile Run<?, ?> owner;

    private InstaboxRunAction(Run<?, ?> run, String nodeName, String sourceSha) {
        this.buildId = run.getExternalizableId();
        this.nodeName = nodeName;
        this.sourceSha = sourceSha;
    }

    static InstaboxRunAction bind(Run<?, ?> run, String node, String source) throws IOException {
        synchronized (run) {
            var found = run.getActions(InstaboxRunAction.class).stream()
                    .filter(action -> node.equals(action.nodeName))
                    .toList();
            if (found.isEmpty()) {
                var action = new InstaboxRunAction(run, node, source);
                run.addAction(action);
                run.save();
                return action;
            }
            var action = found.getFirst();
            if (found.size() != 1 || action.owner != run || !Objects.equals(source, action.sourceSha)) {
                throw new IOException("Conflicting InstaBox allocation report");
            }
            return action;
        }
    }

    @Override
    public void onAttached(Run<?, ?> run) {
        owner = buildId.equals(run.getExternalizableId()) ? run : null;
    }

    @Override
    public void onLoad(Run<?, ?> run) {
        onAttached(run);
    }

    void noAllocation() throws IOException {
        if ("PENDING".equals(cleanup) && machineId == null) {
            cleanup = "NOT_CREATED";
            owner.save();
        }
    }

    void update(String machine, String create, String delete, String problem, boolean completed, String status)
            throws IOException {
        if (machineId != null && !machineId.equals(machine)
                || creationOperationId != null && !creationOperationId.equals(create)) {
            throw new IOException("InstaBox allocation identity changed");
        }
        if (!"PENDING".equals(cleanup) && !cleanup.equals(status)) {
            throw new IOException("InstaBox cleanup has already finished");
        }
        machineId = machine;
        creationOperationId = create;
        deletionOperationId = delete;
        diagnostic = problem;
        taskCompleted = completed;
        cleanup = status;
        owner.save();
    }

    @Exported
    public String getBuildId() {
        return buildId;
    }

    @Exported
    public String getNodeName() {
        return nodeName;
    }

    @Exported
    public String getSourceSha() {
        return sourceSha;
    }

    @Exported
    public String getMachineId() {
        return machineId;
    }

    @Exported
    public String getCreationOperationId() {
        return creationOperationId;
    }

    @Exported
    public String getDeletionOperationId() {
        return deletionOperationId;
    }

    @Exported
    public String getDiagnostic() {
        return diagnostic;
    }

    @Exported
    public String getCleanup() {
        return cleanup;
    }

    @Exported
    public boolean isTaskCompleted() {
        return taskCompleted;
    }

    @Exported
    public String getResult() {
        Run<?, ?> run = owner;
        Result result = run == null || run.isBuilding() ? null : run.getResult();
        return result == null ? null : result.toString();
    }

    @Exported
    public boolean isSuccessful() {
        return "DELETED".equals(cleanup)
                && taskCompleted
                && machineId != null
                && creationOperationId != null
                && deletionOperationId != null
                && diagnostic == null
                && Result.SUCCESS.toString().equals(getResult());
    }
}
