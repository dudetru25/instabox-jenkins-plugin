package io.jenkins.plugins.instabox;

import static org.junit.Assert.*;

import hudson.model.ParametersAction;
import hudson.model.ParametersDefinitionProperty;
import hudson.model.Result;
import hudson.model.StringParameterDefinition;
import hudson.model.StringParameterValue;
import hudson.slaves.RetentionStrategy;
import java.util.Map;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.junit.Rule;
import org.junit.Test;
import org.jvnet.hudson.test.JenkinsRule;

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
        assertEquals(java.util.List.of(holder), jenkins.jenkins.getNodes());
        assertFalse(holder.isRetiring());
        holder.terminate();
    }
}
