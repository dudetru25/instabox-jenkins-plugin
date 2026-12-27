package io.jenkins.plugins.instabox;

import static org.junit.Assert.*;

import hudson.ExtensionList;
import hudson.model.Node;
import hudson.model.ParametersAction;
import hudson.model.ParametersDefinitionProperty;
import hudson.model.Result;
import hudson.model.StringParameterDefinition;
import hudson.model.StringParameterValue;
import hudson.slaves.RetentionStrategy;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import jenkins.model.NodeListener;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.junit.Rule;
import org.junit.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.TestExtension;

/** Exercises the real sandbox-to-native step boundary; no provider credential is installed. */
public class InstaboxAllocateStepTest {
    @Rule
    public JenkinsRule jenkins = new JenkinsRule();

    private InstaboxCloud cloud() {
        var cloud = new InstaboxCloud(
                "fixture-step-cloud",
                "https://provider.invalid",
                "fixture-credential",
                "fixture-linux",
                "ci",
                "/data/fixture-agent",
                "java -version",
                1,
                8,
                16384,
                20,
                60);
        cloud.setResizeDiskGiB(200);
        jenkins.jenkins.clouds.add(cloud);
        return cloud;
    }

    private Map<String, Object> configuration() {
        return Map.of(
                "schemaVersion",
                1,
                "snapshotId",
                "sn_00000000000000000000000000",
                "vcpus",
                8,
                "memoryMiB",
                16384,
                "diskGiB",
                200);
    }

    private InstaboxBuildConfiguration action(WorkflowJob job) {
        return new InstaboxBuildConfiguration(
                "fixture-step-cloud",
                job.getFullName(),
                job.getNextBuildNumber(),
                "SOURCE_SHA",
                "a".repeat(40),
                configuration());
    }

    private hudson.model.ParametersAction source(String revision) {
        return new hudson.model.ParametersAction(new hudson.model.StringParameterValue("SOURCE_SHA", revision));
    }

    @Test
    public void workflowAllocationRequiresTheAdmittedSourceAndConfiguration() throws Exception {
        cloud();
        var job = jenkins.createProject(WorkflowJob.class, "fixture-workflow");
        String revision = "a".repeat(40);
        String configuration = "{\"version\":1}";
        job.addProperty(new ParametersDefinitionProperty(
                new StringParameterDefinition("SOURCE_SHA", revision),
                new StringParameterDefinition("WORKFLOW_CONFIGURATION", configuration)));
        job.setDefinition(new CpsFlowDefinition("instaboxAllocate()", true));

        var stale = new ParametersAction(
                new StringParameterValue("SOURCE_SHA", revision),
                new StringParameterValue("WORKFLOW_CONFIGURATION", "{\"version\":2}"));
        var rejected = jenkins.assertBuildStatus(Result.FAILURE, job.scheduleBuild2(0, stale, action(job)));
        jenkins.assertLogContains("does not match the build source revision", rejected);
        assertTrue(jenkins.jenkins.getNodes().isEmpty());

        var expected = new ParametersAction(
                new StringParameterValue("SOURCE_SHA", revision),
                new StringParameterValue("WORKFLOW_CONFIGURATION", configuration));
        var admitted = action(job);
        jenkins.assertBuildStatusSuccess(job.scheduleBuild2(0, expected, admitted));
        assertEquals(admitted.getExpectedNodeName(), admitted.getNodeName());
    }

    @Test
    public void profileReservationUsesTheAdmittedHeadBranchAndPreservesTheDefaultTemplate() throws Exception {
        var cloud = cloud();
        var job = jenkins.createProject(WorkflowJob.class, "fixture-profile");
        String revision = "a".repeat(40);
        String workflow = """
                {"repository":"fixture/app","branch":"main","pullRequest":222,
                 "pullRequestHeadBranch":"fix/issue-45","sourceSha":"%s"}
                """.formatted(revision);
        job.addProperty(new ParametersDefinitionProperty(
                new StringParameterDefinition("SOURCE_SHA", revision),
                new StringParameterDefinition("WORKFLOW_CONFIGURATION", workflow)));
        var admission = InstaboxBuildConfiguration.reserveProfile(
                cloud.name, job.getFullName(), job.getNextBuildNumber(), "SOURCE_SHA", revision, "fixture-linux");
        job.setDefinition(new CpsFlowDefinition("""
                @com.cloudbees.groovy.cps.NonCPS
                def verifyReservation(build, nodeName) {
                    def worker = jenkins.model.Jenkins.get().getNode(nodeName)
                    def queueItem = { task ->
                        new hudson.model.Queue.BuildableItem(new hudson.model.Queue.WaitingItem(
                            Calendar.getInstance(), task, []))
                    }
                    def owner = [getOwnerExecutable: { build }, getAssignedLabel: { worker.selfLabel },
                        getDefaultAuthentication2: { item -> hudson.security.ACL.SYSTEM2 }] as hudson.model.Queue.Task
                    def unrelated = [getOwnerExecutable: { null }] as hudson.model.Queue.FlyweightTask
                    assert worker.canTake(queueItem(owner)) == null
                    assert worker.canTake(queueItem(unrelated)).shortDescription.contains('reserved')
                    def executor = new hudson.model.Executor(worker.toComputer(), 0)
                    worker.retentionStrategy.taskCompleted(executor, unrelated, 0L)
                    assert !worker.retiring && !worker.used
                }
                assert env.INSTABOX_MACHINE_RESERVED == 'true'
                assert env.INSTABOX_MACHINE_CONFIGURED == null
                def nodeName = instaboxAllocate()
                assert nodeName == '%s'
                verifyReservation(currentBuild.rawBuild, nodeName)
                """.formatted(admission.getExpectedNodeName()), false));
        String expectedNodeName = admission.getExpectedNodeName();
        var removal = ExtensionList.lookupSingleton(ReservedNodeRemoval.class);
        removal.nodeName = expectedNodeName;
        var parameters = new ParametersAction(
                new StringParameterValue("SOURCE_SHA", revision),
                new StringParameterValue("WORKFLOW_CONFIGURATION", workflow));
        jenkins.assertBuildStatusSuccess(job.scheduleBuild2(0, parameters, admission));
        assertEquals(admission.getExpectedNodeName(), admission.getNodeName());
        assertNull(admission.getConfiguration());

        String request = "fixture-profile-capacity";
        var profile = cloud.getProfiles().getFirst();
        // The Workflow's allocation was retired even though it never entered a node.
        assertTrue("Timed out waiting for removal of " + expectedNodeName, removal.removed.await(10, TimeUnit.SECONDS));
        assertNull(jenkins.jenkins.getNode(expectedNodeName));
        String name = cloud.reserveProfileAgent(request, "fixture-linux", workflow, revision);
        var node = (InstaboxAgent) jenkins.jenkins.getNode(name);
        String suffix = name.substring("instabox-".length()).replace("-", "").substring(0, 16);
        assertEquals("instabox-app-fix-issue-45-pr222-issue45-" + suffix, node.getMachineName());
        assertTrue(node.matchesLaunchSettings(profile));
        assertEquals("", node.getLabelString());
        assertEquals(name, cloud.reserveProfileAgent(request, "fixture-linux", workflow, revision));
        assertThrows(
                InstaboxCloud.CapacityUnavailableException.class,
                () -> cloud.reserveProfileAgent("fixture-next-profile", "fixture-linux", workflow, revision));
        node.terminate();
        assertNull(jenkins.jenkins.getNode(name));

        String unicodeName = cloud.reserveProfileAgent(
                "fixture-unicode-ref", "fixture-linux", workflow.replace("fix/issue-45", "修正"), revision);
        var unicodeNode = (InstaboxAgent) jenkins.jenkins.getNode(unicodeName);
        assertTrue(unicodeNode.getMachineName().matches("instabox-app-branch-pr222-[a-f0-9]{16}"));
        unicodeNode.terminate();
    }

    @Test
    public void sandboxedAllocationRequiresTheAdministratorAttachedBuildAction() throws Exception {
        cloud();
        var job = jenkins.createProject(WorkflowJob.class, "fixture-step");
        job.setDefinition(new CpsFlowDefinition("instaboxAllocate()", true));
        var missing = jenkins.assertBuildStatus(Result.FAILURE, job.scheduleBuild2(0));
        jenkins.assertLogContains("single trusted InstaBox build configuration", missing);
        assertTrue(jenkins.jenkins.getNodes().isEmpty());
        var mismatch =
                jenkins.assertBuildStatus(Result.FAILURE, job.scheduleBuild2(0, source("b".repeat(40)), action(job)));
        jenkins.assertLogContains("does not match the build source revision", mismatch);
        assertTrue(jenkins.jenkins.getNodes().isEmpty());
        var action = action(job);
        job.setDefinition(
                new CpsFlowDefinition("assert instaboxAllocate() == '" + action.getExpectedNodeName() + "'", true));
        var run = jenkins.assertBuildStatusSuccess(job.scheduleBuild2(0, source("a".repeat(40)), action));
        assertEquals(
                action.getConfiguration(),
                run.getAction(InstaboxBuildConfiguration.class).getConfiguration());
        assertEquals(action.getExpectedNodeName(), action.getNodeName());
        // Completion requests cleanup even when this Pipeline never enters its allocated node.
        var node = (InstaboxAgent) jenkins.jenkins.getNode(action.getNodeName());
        assertTrue(node == null || node.isRetiring());
        var copied = jenkins.assertBuildStatus(Result.FAILURE, job.scheduleBuild2(0, source("a".repeat(40)), action));
        jenkins.assertLogContains("does not own this active build", copied);
        assertEquals(run.getExternalizableId(), action.getBuildId());
    }

    @Test
    public void queuedAllocationResumesWhenCapacityIsReleasedAndRetiresItsOneMachine() throws Exception {
        var cloud = cloud();
        String holderName = cloud.provisionConfiguredAgent("fixture-capacity-holder", configuration());
        var holder = (InstaboxAgent) jenkins.jenkins.getNode(holderName);
        holder.setRetentionStrategy(RetentionStrategy.NOOP);
        holder.setLauncher(new hudson.slaves.JNLPLauncher());
        var job = jenkins.createProject(WorkflowJob.class, "fixture-resume");
        var action = action(job);
        job.setDefinition(
                new CpsFlowDefinition("assert instaboxAllocate() == '" + action.getExpectedNodeName() + "'", true));
        var future = job.scheduleBuild2(0, source("a".repeat(40)), action);
        var run = future.getStartCondition().get(30, java.util.concurrent.TimeUnit.SECONDS);
        jenkins.waitForMessage("Waiting for InstaBox cloud capacity", run);
        assertNull(action.getNodeName());
        // The holder never requested a provider machine, so release needs no provider call.
        holder.terminate();
        jenkins.assertBuildStatusSuccess(jenkins.waitForCompletion(run));
        String log = JenkinsRule.getLog(run);
        assertEquals(
                log.indexOf("Waiting for InstaBox cloud capacity"),
                log.lastIndexOf("Waiting for InstaBox cloud capacity"));
        assertEquals(action.getExpectedNodeName(), action.getNodeName());
        assertNull(jenkins.jenkins.getNode(holderName));
        for (var node : jenkins.jenkins.getNodes()) {
            assertEquals(action.getExpectedNodeName(), node.getNodeName());
            assertTrue(((InstaboxAgent) node).isRetiring());
        }
    }

    @Test
    public void lateCompletionCannotRetireANewBuildUsingTheSameJobNameAndNumber() throws Exception {
        cloud();
        String name = "recreated-job";
        var old = jenkins.createProject(WorkflowJob.class, name);
        old.setDefinition(new CpsFlowDefinition("return", true));
        var previous = action(old);
        var original =
                jenkins.assertBuildStatusSuccess(old.scheduleBuild2(0, source(previous.getSourceSha()), previous));
        old.delete();

        var replacement = jenkins.createProject(WorkflowJob.class, name);
        replacement.setDefinition(new CpsFlowDefinition("instaboxAllocate(); echo 'Allocated again'; sleep 120", true));
        var current = action(replacement);
        assertEquals(previous.getExpectedNodeName(), current.getExpectedNodeName());
        var run = replacement
                .scheduleBuild2(0, source(current.getSourceSha()), current)
                .getStartCondition()
                .get(30, TimeUnit.SECONDS);
        jenkins.waitForMessage("Allocated again", run);
        var node = (InstaboxAgent) jenkins.jenkins.getNode(current.getExpectedNodeName());
        assertNotNull(node);
        try {
            previous.retire(original);
            assertFalse(node.isRetiring());
            assertSame(node, jenkins.jenkins.getNode(node.getNodeName()));
            assertEquals("PENDING", run.getAction(InstaboxRunAction.class).getCleanup());
        } finally {
            run.doStop();
            jenkins.assertBuildStatus(Result.ABORTED, jenkins.waitForCompletion(run));
        }
    }

    @Test
    public void cancellationWhileCapacityIsFullCreatesNoExtraMachine() throws Exception {
        var cloud = cloud();
        String holderName = cloud.provisionConfiguredAgent("fixture-capacity-holder", configuration());
        var holder = (InstaboxAgent) jenkins.jenkins.getNode(holderName);
        holder.setRetentionStrategy(RetentionStrategy.NOOP);
        holder.setLauncher(new hudson.slaves.JNLPLauncher());
        var job = jenkins.createProject(WorkflowJob.class, "fixture-cancel");
        job.setDefinition(new CpsFlowDefinition("instaboxAllocate()", true));
        var action = action(job);
        var future = job.scheduleBuild2(0, source("a".repeat(40)), action);
        var run = future.getStartCondition().get(30, java.util.concurrent.TimeUnit.SECONDS);
        jenkins.waitForMessage("Waiting for InstaBox cloud capacity", run);
        run.doStop();
        jenkins.assertBuildStatus(Result.ABORTED, jenkins.waitForCompletion(run));
        assertNull(action.getNodeName());
        var report = run.getAction(InstaboxRunAction.class);
        assertEquals("ABORTED", report.getResult());
        assertEquals("NOT_CREATED", report.getCleanup());
        assertEquals(action.getExpectedNodeName(), report.getNodeName());
        assertEquals(action.getSourceSha(), report.getSourceSha());
        assertNull(report.getMachineId());
        assertFalse(report.isSuccessful());
        assertEquals(java.util.List.of(holder), jenkins.jenkins.getNodes());
        assertFalse(holder.isRetiring());
        holder.terminate();
    }

    @TestExtension("profileReservationUsesTheAdmittedHeadBranchAndPreservesTheDefaultTemplate")
    public static class ReservedNodeRemoval extends NodeListener {
        private final CountDownLatch removed = new CountDownLatch(1);
        private volatile String nodeName;

        @Override
        protected void onDeleted(Node node) {
            if (node.getNodeName().equals(nodeName)) {
                removed.countDown();
            }
        }
    }
}
