package io.jenkins.plugins.instabox;

import static org.junit.Assert.*;

import hudson.model.FreeStyleProject;
import hudson.model.Result;
import hudson.slaves.JNLPLauncher;
import hudson.slaves.RetentionStrategy;
import hudson.slaves.SlaveComputer;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.jvnet.hudson.test.JenkinsRule;

public class InstaboxRecoveryTest {
    private static final String MACHINE = "m_" + "0".repeat(26);
    private static final String CREATE = "op_" + "1".repeat(26);
    private static final String DELETE = "op_" + "2".repeat(26);
    private static final String NODE = "instabox-fixture-recover";
    private static final String SHA = "a".repeat(40);
    private final InstaboxClientTest.RecordingClient transport = new InstaboxClientTest.RecordingClient();
    private final InstaboxClient api = new InstaboxClient("https://provider.invalid", "fixture-credential", transport);

    @Rule
    public JenkinsRule jenkins = new JenkinsRule();

    @Rule
    public TemporaryFolder workspace = new TemporaryFolder();

    private InstaboxCloud cloud() throws Exception {
        var profile = InstaboxCloudConfigurationTest.linuxProfile(
                "universal", workspace.newFolder().getAbsolutePath(), 2, 4096, 15);
        return new InstaboxCloud(
                "fixture-cloud", "https://provider.invalid", "missing-credential", 1, List.of(profile));
    }

    private InstaboxAgent node(boolean online) throws Exception {
        var cloud = cloud();
        var node = new InstaboxAgent(NODE, cloud, cloud.getProfiles().getFirst());
        if (online) {
            node.setLauncher(jenkins.createComputerLauncher(null));
        } else {
            node.setRetentionStrategy(RetentionStrategy.NOOP);
            node.setLauncher(new JNLPLauncher());
        }
        jenkins.jenkins.addNode(node);
        return node;
    }

    private void operation(int status, String id, String type, String state) {
        transport.reply(status, """
                {"id":"%s","machineId":"%s","type":"%s","state":"%s"}
                """.formatted(id, MACHINE, type, state));
    }

    private void machine(String name) {
        transport.reply(200, """
                {"id":"%s","name":"%s","state":"stopped","runtime":{"ready":false}}
                """.formatted(MACHINE, name));
    }

    private void created(InstaboxAgent node) throws Exception {
        operation(202, CREATE, "create", "queued");
        operation(200, CREATE, "create", "succeeded");
        assertEquals(MACHINE, node.ensureMachine(api).id());
    }

    private void deleted(String id) {
        operation(200, id, "delete", "succeeded");
        transport.reply(404, "");
    }

    @Test
    public void executorCompletionAndVerifiedRemovalSurviveReloadAndDuplicateCallbacks() throws Exception {
        var node = node(true);
        created(node);
        jenkins.waitOnline(node);
        var job = jenkins.createFreeStyleProject("fixture-executor");
        job.setAssignedNode(node);
        var run = jenkins.buildAndAssertSuccess(job);
        jenkins.waitUntilNoActivity();
        assertTrue(node.isUsed());
        assertTrue(node.isRetiring());
        var report = run.getAction(InstaboxRunAction.class);
        assertNotNull(report);
        assertTrue(report.isTaskCompleted());
        assertEquals(run.getExternalizableId(), report.getBuildId());
        assertEquals("SUCCESS", report.getResult());
        assertFalse(report.isSuccessful());
        machine(NODE);
        operation(202, DELETE, "delete", "queued");
        operation(200, DELETE, "delete", "running");
        assertThrows(IOException.class, () -> node.reconcile(api));
        assertEquals("PENDING", report.getCleanup());
        assertEquals(DELETE, report.getDeletionOperationId());
        assertFalse(report.isSuccessful());
        // Keep both the actual node and build on disk and resume with a fresh copy of each.
        jenkins.jenkins.reload();
        var restored = (InstaboxAgent) jenkins.jenkins.getNode(NODE);
        assertTrue(restored.isRetiring());
        assertFalse(restored.canRetryLaunch());
        var build = jenkins.jenkins
                .getItemByFullName("fixture-executor", FreeStyleProject.class)
                .getLastBuild();
        var persisted = build.getAction(InstaboxRunAction.class);
        assertEquals(MACHINE, persisted.getMachineId());
        assertEquals(CREATE, persisted.getCreationOperationId());
        assertEquals(DELETE, persisted.getDeletionOperationId());
        operation(200, DELETE, "delete", "succeeded");
        machine(NODE);
        assertThrows(IOException.class, () -> restored.reconcile(api));
        assertFalse(persisted.isSuccessful());
        deleted(DELETE);
        restored.reconcile(api);
        restored.reconcile(api);
        restored.terminate();
        restored.terminate();
        assertEquals(
                1,
                transport.requests.stream()
                        .filter(r -> r.method().equals("DELETE"))
                        .count());
        assertNull(jenkins.jenkins.getNode(NODE));
        assertEquals("DELETED", persisted.getCleanup());
        assertTrue(persisted.isSuccessful());
        String json = jenkins.createWebClient()
                .goTo(
                        build.getUrl() + "api/json?tree=actions[buildId,machineId,successful,cleanup]",
                        "application/json")
                .getWebResponse()
                .getContentAsString();
        assertTrue(json.contains(MACHINE));
        assertTrue(json.contains("\"successful\":true"));
        assertFalse(json.contains("credential"));
        String page = jenkins.createWebClient().goTo(build.getUrl()).asNormalizedText();
        assertTrue(page.contains("Machine deletion verified"));
        assertFalse(page.contains("missing-credential"));
    }

    @Test
    public void duplicateRetirementWaitsForTheDeletionCheckpoint() throws Exception {
        var node = node(false);
        var run = jenkins.buildAndAssertSuccess(jenkins.createFreeStyleProject());
        node.bindOwner(run, SHA);
        created(node);
        node.requestRetirement();
        machine(NODE);
        operation(202, DELETE, "delete", "queued");
        deleted(DELETE);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var delayed = new InstaboxClientTest.RecordingClient() {
            @Override
            public <T> java.net.http.HttpResponse<T> send(
                    java.net.http.HttpRequest request, java.net.http.HttpResponse.BodyHandler<T> handler)
                    throws IOException, InterruptedException {
                if (request.uri().getPath().equals("/v1/operations/" + DELETE)) {
                    entered.countDown();
                    if (!release.await(30, TimeUnit.SECONDS)) throw new IOException("Deletion fixture timed out");
                }
                return transport.send(request, handler);
            }
        };
        var client = new InstaboxClient("https://provider.invalid", "fixture-credential", delayed);
        var report = run.getAction(InstaboxRunAction.class);
        try (var executor = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var reconciliation = executor.submit(() -> {
                node.reconcile(client);
                return null;
            });
            var started = new CountDownLatch(1);
            assertTrue(entered.await(30, TimeUnit.SECONDS));
            var duplicate = executor.submit(() -> {
                started.countDown();
                node.terminate();
                return null;
            });
            try {
                assertTrue(started.await(5, TimeUnit.SECONDS));
                assertThrows(
                        java.util.concurrent.TimeoutException.class, () -> duplicate.get(300, TimeUnit.MILLISECONDS));
                assertSame(node, jenkins.jenkins.getNode(NODE));
                assertEquals("PENDING", report.getCleanup());
            } finally {
                release.countDown();
            }
            reconciliation.get(30, TimeUnit.SECONDS);
            duplicate.get(30, TimeUnit.SECONDS);
        }
        assertEquals("DELETED", report.getCleanup());
        assertNull(jenkins.jenkins.getNode(NODE));
        assertEquals(
                1,
                transport.requests.stream()
                        .filter(r -> r.method().equals("DELETE"))
                        .count());
    }

    @Test
    public void cancellationReplaysAmbiguousCreateButNeverAdoptsByNameOrTreatsAnEarlyMissAsDeletion() throws Exception {
        var node = node(false);
        var run = jenkins.buildAndAssertSuccess(jenkins.createFreeStyleProject());
        node.bindOwner(run, SHA);
        var report = run.getAction(InstaboxRunAction.class);
        transport.reply(503, "lost response");
        assertThrows(IOException.class, () -> node.ensureMachine(api));
        node.requestRetirement();
        operation(202, CREATE, "create", "queued");
        operation(200, CREATE, "create", "succeeded");
        transport.reply(404, "");
        assertThrows(IOException.class, () -> node.reconcile(api));
        assertEquals("PENDING", report.getCleanup());
        assertEquals(
                transport.requests.get(0).headers().firstValue("Idempotency-Key"),
                transport.requests.get(1).headers().firstValue("Idempotency-Key"));
        assertEquals(
                InstaboxClientTest.readBody(transport.requests.get(0)),
                InstaboxClientTest.readBody(transport.requests.get(1)));
        machine("instabox-unrelated");
        assertThrows(IOException.class, () -> node.reconcile(api));
        assertTrue(transport.requests.stream().noneMatch(r -> r.method().equals("DELETE")));
        machine(NODE);
        operation(202, DELETE, "delete", "queued");
        deleted(DELETE);
        node.reconcile(api);
        node.terminate();
        assertEquals("DELETED", report.getCleanup());
        assertEquals(SHA, report.getSourceSha());
        assertFalse("A missing executor outcome cannot pass", report.isSuccessful());
    }

    @Test
    public void admittedPipelineMatchesItsSourceCommandStatusOutputsAndDeletion() throws Exception {
        var cloud = cloud();
        jenkins.jenkins.clouds.add(cloud);
        var job = jenkins.createProject(org.jenkinsci.plugins.workflow.job.WorkflowJob.class, "fixture-admission");
        String workflow = """
                {"repository":"fixture/application","branch":"main","sourceSha":"%s"}
                """.formatted(SHA);
        job.addProperty(new hudson.model.ParametersDefinitionProperty(
                new hudson.model.StringParameterDefinition("SOURCE_SHA", SHA),
                new hudson.model.StringParameterDefinition("WORKFLOW_CONFIGURATION", workflow)));
        var admission = InstaboxBuildConfiguration.reserveProfile(
                cloud.name, job.getFullName(), job.getNextBuildNumber(), "SOURCE_SHA", SHA, "fixture-linux");
        String name = admission.getExpectedNodeName();
        byte[] source = java.nio.file.Files.readAllBytes(
                java.nio.file.Path.of("src/main/java/io/jenkins/plugins/instabox/InstaboxValidation.java"));
        job.setDefinition(
                new org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition(InstaboxLiveIT.pipeline(source), true));
        var parameters = new hudson.model.ParametersAction(
                new hudson.model.StringParameterValue("SOURCE_SHA", SHA),
                new hudson.model.StringParameterValue("WORKFLOW_CONFIGURATION", workflow));
        var future = job.scheduleBuild2(0, parameters, admission);
        var run = future.getStartCondition().get(30, java.util.concurrent.TimeUnit.SECONDS);
        jenkins.waitForMessage("[Pipeline] node", run);
        // Use the actual admitted node. Only the provider transport and remote process are local fixtures.
        var node = (InstaboxAgent) jenkins.jenkins.getNode(name);
        assertTrue(node.owns(run));
        created(node);
        node.setLauncher(jenkins.createComputerLauncher(null));
        node.markConnected();
        jenkins.jenkins.setNodes(List.of(node)); // Refresh the launcher cached by SlaveComputer.
        jenkins.waitOnline(node);
        jenkins.assertBuildStatusSuccess(future.get(60, java.util.concurrent.TimeUnit.SECONDS));
        jenkins.waitUntilNoActivity();
        var report = run.getAction(InstaboxRunAction.class);
        assertEquals(SHA, report.getSourceSha());
        assertEquals(name, report.getNodeName());
        assertTrue(report.isTaskCompleted());
        assertFalse(report.isSuccessful());
        machine(node.getMachineName());
        operation(202, DELETE, "delete", "queued");
        deleted(DELETE);
        node.reconcile(api);
        node.terminate();
        assertTrue(report.isSuccessful());
        InstaboxLiveIT.assertOutputs(run, source, SHA);
    }

    @Test
    public void controllerResolvesTheSystemCredentialOnlyWhileAvailable() throws Exception {
        var node = node(false);
        var credential = new org.jenkinsci.plugins.plaincredentials.impl.StringCredentialsImpl(
                com.cloudbees.plugins.credentials.CredentialsScope.SYSTEM,
                "missing-credential",
                null,
                hudson.util.Secret.fromString("fixture-credential"));
        var store = com.cloudbees.plugins.credentials.SystemCredentialsProvider.getInstance()
                .getCredentials();
        store.add(credential);
        try {
            assertNotNull(node.client());
        } finally {
            store.remove(credential);
        }
        assertThrows(IOException.class, node::client);
        node.terminate();
    }

    @Test
    public void missingCredentialReachesTheOwnerWithoutExposingTheReferenceOrCreatingAMachine() throws Exception {
        var node = node(false);
        var run = jenkins.buildAndAssertSuccess(jenkins.createFreeStyleProject());
        node.bindOwner(run, SHA);
        var launcher = new InstaboxLauncher();
        assertThrows(
                IOException.class,
                () -> launcher.launch((SlaveComputer) node.toComputer(), hudson.model.TaskListener.NULL));
        var report = run.getAction(InstaboxRunAction.class);
        assertEquals("Provider credential unavailable", report.getDiagnostic());
        assertNull(report.getMachineId());
        node.terminate();
        assertEquals("NOT_CREATED", report.getCleanup());
        assertFalse(report.isSuccessful());
    }

    @Test
    public void lockedWindowsWorkspaceDoesNotPreventVerifiedDisposal() throws Exception {
        var profile = InstaboxCloudConfigurationTest.windowsProfile("windows-build", "C:\\Build Files", 4, 8192);
        var node = new InstaboxAgent(
                NODE,
                new InstaboxCloud("windows", "https://provider.invalid", "missing-credential", 1, List.of(profile)),
                profile);
        node.setRetentionStrategy(RetentionStrategy.NOOP);
        node.setLauncher(new JNLPLauncher());
        jenkins.jenkins.addNode(node);
        created(node);
        node.markPrepared();
        node.requestRetirement();
        machine("instabox-unrelated");
        assertThrows(IOException.class, () -> node.reconcile(api));
        assertEquals(3, transport.requests.size());
        transport.reply(200, """
                {"id":"%s","name":"%s","state":"running","runtime":{"ready":true}}
                """.formatted(MACHINE, NODE));
        transport.reply(200, """
                {"stdout":"","stderr":"locked","exitCode":1,"timedOut":false,"truncated":false}
                """);
        operation(202, DELETE, "delete", "queued");
        deleted(DELETE);
        node.reconcile(api);
        assertEquals(
                "/v1/machines/" + MACHINE + "/exec",
                transport.requests.get(4).uri().getPath());
        assertTrue(InstaboxClientTest.readBody(transport.requests.get(4)).contains(InstaboxWindows.stop(NODE)));
        assertEquals("DELETE", transport.requests.get(5).method());
        node.terminate();
        assertNull(jenkins.jenkins.getNode(NODE));
    }

    @Test
    public void abortAfterCheckoutPreservesTheArchivedOutputButDoesNotPass() throws Exception {
        var node = node(true);
        created(node);
        jenkins.waitOnline(node);
        var job = jenkins.createProject(org.jenkinsci.plugins.workflow.job.WorkflowJob.class, "fixture-abort");
        job.setDefinition(new org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition("""
                node('instabox-fixture-recover') {
                    writeFile file: 'checkout.txt', text: 'checked out'
                    archiveArtifacts artifacts: 'checkout.txt'
                    echo 'Checkout archived'
                    sleep 300
                }
                """, true));
        var run = job.scheduleBuild2(0).getStartCondition().get(30, java.util.concurrent.TimeUnit.SECONDS);
        jenkins.waitForMessage("Checkout archived", run);
        var computer = (SlaveComputer) node.toComputer();
        computer.setTemporaryOfflineCause(new hudson.slaves.OfflineCause.ByCLI("Drain after this build"));
        assertTrue(computer.isOffline());
        assertNotNull(computer.getChannel());
        ((InstaboxRetention) node.getRetentionStrategy()).check(computer);
        assertFalse("A connected build must survive a temporary offline mark", node.isRetiring());
        computer.setTemporaryOfflineCause(null);
        var report = run.getAction(InstaboxRunAction.class);
        assertNotNull(report);
        assertNull(report.getResult());
        assertFalse(report.isSuccessful());
        run.doStop();
        jenkins.assertBuildStatus(Result.ABORTED, jenkins.waitForCompletion(run));
        jenkins.waitUntilNoActivity();
        assertEquals("ABORTED", report.getResult());
        assertTrue(node.isRetiring());
        machine(NODE);
        operation(202, DELETE, "delete", "queued");
        deleted(DELETE);
        node.reconcile(api);
        node.terminate();
        assertEquals("DELETED", report.getCleanup());
        assertFalse(report.isSuccessful());
        try (var archive = run.getArtifactManager().root().child("checkout.txt").open()) {
            assertEquals("checked out", new String(archive.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
        }
    }

    @Test
    public void retryChangesTheDeleteKeyOnlyAfterAConfirmedFailure() throws Exception {
        var node = node(false);
        created(node);
        node.requestRetirement();
        machine(NODE);
        transport.reply(503, "lost response");
        assertThrows(IOException.class, () -> node.reconcile(api));
        // Neither an empty lookup nor a missing DELETE response proves the original request completed.
        transport.reply(404, "");
        transport.reply(404, "");
        assertThrows(InstaboxClient.ApiException.class, () -> node.reconcile(api));
        assertSame(node, jenkins.jenkins.getNode(NODE));
        transport.reply(404, "");
        operation(202, DELETE, "delete", "queued");
        operation(200, DELETE, "delete", "failed");
        assertThrows(IOException.class, () -> node.reconcile(api));
        assertSame(node, jenkins.jenkins.getNode(NODE));
        machine(NODE);
        String retry = "op_" + "3".repeat(26);
        operation(202, retry, "delete", "queued");
        deleted(retry);
        node.reconcile(api);
        node.terminate();
        var keys = transport.requests.stream()
                .filter(r -> r.method().equals("DELETE"))
                .map(r -> r.headers().firstValue("Idempotency-Key").orElseThrow())
                .toList();
        assertEquals(
                List.of(
                        "delete-" + MACHINE,
                        "delete-" + MACHINE,
                        "delete-" + MACHINE,
                        "delete-" + MACHINE + "-" + DELETE),
                keys);
    }

    @Test
    public void reconnectAfterRestartClearsOnlyTheRecoveredLaunchFailure() throws Exception {
        var node = node(false);
        var job = jenkins.createFreeStyleProject("fixture-reconnect");
        var run = jenkins.buildAndAssertSuccess(job);
        node.bindOwner(run, SHA);
        created(node);
        node.problem("machine creation (HTTP 503)");
        node.markConnected();
        assertNull(run.getAction(InstaboxRunAction.class).getDiagnostic());
        jenkins.jenkins.reload();
        var restored = (InstaboxAgent) jenkins.jenkins.getNode(NODE);
        var report = jenkins.jenkins
                .getItemByFullName("fixture-reconnect", FreeStyleProject.class)
                .getLastBuild()
                .getAction(InstaboxRunAction.class);
        restored.problem("machine readiness (HTTP 503)");
        assertEquals("machine readiness (HTTP 503)", report.getDiagnostic());
        restored.markConnected();
        assertNull(report.getDiagnostic());
        restored.markUsed();
        restored.problem("Agent connection lost");
        restored.markConnected();
        assertEquals("Agent connection lost", report.getDiagnostic());
    }

    @Test
    public void lostConnectionAndDuplicateDisconnectCannotTurnFailureIntoSuccess() throws Exception {
        var node = node(false);
        var job = jenkins.createFreeStyleProject();
        job.getBuildersList().add(new org.jvnet.hudson.test.FailureBuilder());
        var run = jenkins.buildAndAssertStatus(Result.FAILURE, job);
        node.bindOwner(run, SHA);
        created(node);
        node.markUsed();
        node.setRetentionStrategy(new InstaboxRetention());
        var launcher = new InstaboxLauncher();
        var computer = (SlaveComputer) node.toComputer();
        launcher.afterDisconnect(computer, hudson.model.TaskListener.NULL);
        launcher.afterDisconnect(computer, hudson.model.TaskListener.NULL);
        assertTrue(node.isRetiring());
        var report = run.getAction(InstaboxRunAction.class);
        assertEquals("Agent connection lost", report.getDiagnostic());
        assertEquals("FAILURE", report.getResult());
        assertEquals("PENDING", report.getCleanup());
        machine(NODE);
        operation(202, DELETE, "delete", "queued");
        deleted(DELETE);
        node.reconcile(api);
        node.terminate();
        assertEquals("DELETED", report.getCleanup());
        assertFalse(report.isSuccessful());
    }
}
