package io.jenkins.plugins.instabox;

import hudson.Extension;
import hudson.model.EnvironmentContributor;
import hudson.model.InvisibleAction;
import hudson.model.Job;
import hudson.model.ParameterValue;
import hudson.model.ParametersAction;
import hudson.model.ParametersDefinitionProperty;
import hudson.model.Run;
import hudson.model.StringParameterDefinition;
import hudson.model.StringParameterValue;
import hudson.model.TaskListener;
import hudson.model.listeners.RunListener;
import hudson.security.ACL;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import jenkins.model.Jenkins;
import jenkins.model.RunAction2;

/** Created by trusted admission, never from repository Pipeline arguments. */
public final class InstaboxBuildConfiguration extends InvisibleAction implements RunAction2 {
    private static final String WORKFLOW_CONFIGURATION = "WORKFLOW_CONFIGURATION";

    private final String cloudName;
    private final InstaboxMachineConfiguration configuration;
    private final String profileLabel;
    private final String buildId;
    private final String sourceParameter;
    private final String sourceSha;
    private final String workflowConfiguration;
    private String nodeName;
    private boolean closed;
    private transient Run<?, ?> owner;

    public InstaboxBuildConfiguration(
            String cloudName,
            String jobName,
            int buildNumber,
            String sourceParameter,
            String sourceSha,
            Map<String, ?> configuration) {
        this(cloudName, jobName, buildNumber, sourceParameter, sourceSha, configuration, null);
    }

    /** Reserve the admin-selected profile without overriding its machine settings. */
    public static InstaboxBuildConfiguration reserveProfile(
            String cloudName,
            String jobName,
            int buildNumber,
            String sourceParameter,
            String sourceSha,
            String profileLabel) {
        Jenkins.get().checkPermission(Jenkins.ADMINISTER);
        if (profileLabel == null || profileLabel.isBlank()) {
            throw new IllegalArgumentException("An admitted InstaBox profile label is required");
        }
        return new InstaboxBuildConfiguration(
                cloudName, jobName, buildNumber, sourceParameter, sourceSha, null, profileLabel);
    }

    private InstaboxBuildConfiguration(
            String cloudName,
            String jobName,
            int buildNumber,
            String sourceParameter,
            String sourceSha,
            Map<String, ?> configuration,
            String profileLabel) {
        Jenkins.get().checkPermission(Jenkins.ADMINISTER);
        if (jobName == null
                || !jobName.matches("[A-Za-z0-9_-]+(?:/[A-Za-z0-9_-]+)*")
                || buildNumber < 1
                || sourceParameter == null
                || !sourceParameter.matches("[A-Z][A-Z0-9_]{0,127}")
                || sourceSha == null
                || !sourceSha.matches("[a-f0-9]{40}")) {
            throw new IllegalArgumentException("An exact admitted job, build number and source revision are required");
        }
        if (!(Jenkins.get().getCloud(cloudName) instanceof InstaboxCloud cloud)) {
            throw new IllegalArgumentException("The admitted InstaBox cloud is unavailable");
        }
        this.profileLabel = profileLabel;
        this.configuration = profileLabel == null ? InstaboxMachineConfiguration.fromMap(configuration) : null;
        if (profileLabel == null) {
            cloud.profileForConfiguration(this.configuration);
        } else {
            cloud.profileForReservation(profileLabel);
        }
        this.cloudName = cloudName;
        buildId = jobName + "#" + buildNumber;
        this.sourceParameter = sourceParameter;
        this.sourceSha = sourceSha;
        workflowConfiguration = admittedWorkflowConfiguration(jobName);
        if (profileLabel != null) machineName();
    }

    String machineName() {
        String node = getExpectedNodeName();
        String machine = InstaboxMachineName.forBuild(node, workflowConfiguration, sourceSha);
        if (profileLabel != null && machine.equals(node)) {
            throw new IllegalArgumentException("A profile reservation requires an admitted machine name");
        }
        return machine;
    }

    InstaboxMachineConfiguration machineConfiguration() {
        return configuration;
    }

    /** Bind the trusted job default at admission. The Pipeline cannot replace it at allocation. */
    private static String admittedWorkflowConfiguration(String jobName) {
        if (!(Jenkins.get().getItemByFullName(jobName) instanceof Job<?, ?> job)) return null;
        var parameters = job.getProperty(ParametersDefinitionProperty.class);
        var definition = parameters == null ? null : parameters.getParameterDefinition(WORKFLOW_CONFIGURATION);
        if (definition == null) return null;
        if (!(definition instanceof StringParameterDefinition workflow)
                || workflow.getDefaultValue() == null
                || workflow.getDefaultValue().isBlank()) {
            throw new IllegalArgumentException("The admitted job requires a valid workflow configuration default");
        }
        return workflow.getDefaultValue();
    }

    private static boolean matchesParameter(ParameterValue parameter, String name, String expected) {
        return parameter instanceof StringParameterValue value
                && name.equals(value.getName())
                && expected.equals(value.getValue());
    }

    public String getCloudName() {
        return cloudName;
    }

    public Map<String, Object> getConfiguration() {
        return configuration == null ? null : configuration.toMap();
    }

    public String getProfileLabel() {
        return profileLabel;
    }

    public String getBuildId() {
        return buildId;
    }

    public String getSourceParameter() {
        return sourceParameter;
    }

    public String getSourceSha() {
        return sourceSha;
    }

    public synchronized String getNodeName() {
        return nodeName;
    }

    public String getExpectedNodeName() {
        return InstaboxMachineName.PREFIX
                + UUID.nameUUIDFromBytes((cloudName + ":" + requestId()).getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public synchronized void onAttached(Run<?, ?> run) {
        owner = buildId.equals(run.getExternalizableId()) ? run : null;
    }

    @Override
    public void onLoad(Run<?, ?> run) {
        onAttached(run);
    }

    String requestId() {
        return "build-" + UUID.nameUUIDFromBytes(buildId.getBytes(StandardCharsets.UTF_8));
    }

    synchronized String allocate(Run<?, ?> run) throws IOException, hudson.model.Descriptor.FormException {
        if (owner != run
                || closed
                || !run.isBuilding()
                || run.getActions(InstaboxBuildConfiguration.class).size() != 1) {
            throw new IOException("The admitted machine configuration does not own this active build");
        }
        var parameters = run.getActions(ParametersAction.class);
        List<ParameterValue> supplied =
                parameters.size() == 1 ? parameters.getFirst().getAllParameters() : List.of();
        if (supplied.size() != (workflowConfiguration == null ? 1 : 2)
                || !matchesParameter(supplied.getFirst(), sourceParameter, sourceSha)
                || (workflowConfiguration != null
                        && !matchesParameter(supplied.get(1), WORKFLOW_CONFIGURATION, workflowConfiguration))) {
            throw new IOException(
                    "Admitted machine configuration does not match the build source revision or workflow configuration");
        }
        if (!(Jenkins.get().getCloud(cloudName) instanceof InstaboxCloud cloud)) {
            throw new IOException("The admitted InstaBox cloud is unavailable");
        }
        String expected = getExpectedNodeName();
        var report = InstaboxRunAction.bind(run, expected, sourceSha);
        if (!"PENDING".equals(report.getCleanup())
                || (nodeName != null && Jenkins.get().getNode(expected) == null)) {
            throw new IOException("The original InstaBox allocation has already retired");
        }
        // Only a validated action created by an administrator can reach this privileged boundary.
        try (var ignored = ACL.as2(ACL.SYSTEM2)) {
            String allocated = cloud.provisionOwnedAgent(this, run);
            if (nodeName == null) {
                nodeName = allocated;
                run.save();
            }
            return allocated;
        }
    }

    boolean ownsReservation(Run<?, ?> run, InstaboxAgent agent) {
        return buildId.equals(run.getExternalizableId())
                && cloudName.equals(agent.getCloudName())
                && agent.owns(run)
                && agent.matchesRequest(requestId(), configuration);
    }

    synchronized void retire(Run<?, ?> run) throws IOException {
        if (owner != run) throw new IOException("Machine configuration ownership does not match the build");
        // Ignore callbacks from a deleted job before writing a replacement's build.xml or touching its node.
        try (var ignored = ACL.as2(ACL.SYSTEM2)) {
            if (Run.fromExternalizableId(buildId) != run) return;
        }
        closed = true;
        run.save();
        String expected = getExpectedNodeName();
        var node = Jenkins.get().getNode(expected);
        if (node instanceof InstaboxAgent agent && ownsReservation(run, agent)) {
            agent.requestRetirement();
            if (agent.toComputer() instanceof hudson.slaves.SlaveComputer computer
                    && agent.getRetentionStrategy() instanceof InstaboxRetention retention) {
                retention.retire(computer, agent);
            }
        } else if (nodeName == null && node == null) {
            InstaboxRunAction.bind(run, expected, sourceSha).noAllocation();
        }
    }

    @Extension
    public static final class Environment extends EnvironmentContributor {
        @Override
        public void buildEnvironmentFor(Run run, hudson.EnvVars environment, TaskListener listener) throws IOException {
            var actions = run.getActions(InstaboxBuildConfiguration.class);
            if (actions.size() > 1) throw new IOException("Build has conflicting admitted machine configurations");
            if (!actions.isEmpty()) {
                String name = actions.getFirst().profileLabel == null
                        ? "INSTABOX_MACHINE_CONFIGURED"
                        : "INSTABOX_MACHINE_RESERVED";
                environment.put(name, "true");
            }
        }
    }

    @Extension
    public static final class Lifecycle extends RunListener<Run<?, ?>> {
        @Override
        public void onCompleted(Run<?, ?> run, TaskListener listener) {
            for (var action : run.getActions(InstaboxBuildConfiguration.class)) {
                try {
                    action.retire(run);
                } catch (IOException error) {
                    listener.error("InstaBox retirement is incomplete; ownership is retained");
                }
            }
        }
    }
}
