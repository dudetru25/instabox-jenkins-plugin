package io.jenkins.plugins.instabox;

import static io.jenkins.plugins.instabox.InstaboxCloudConfigurationTest.cloudState;
import static io.jenkins.plugins.instabox.InstaboxCloudConfigurationTest.configuredCloud;
import static io.jenkins.plugins.instabox.InstaboxCloudConfigurationTest.linuxProfile;
import static io.jenkins.plugins.instabox.InstaboxCloudConfigurationTest.profile;
import static org.junit.Assert.*;

import hudson.model.Label;
import hudson.model.ParametersAction;
import hudson.model.ParametersDefinitionProperty;
import hudson.model.StringParameterDefinition;
import hudson.model.StringParameterValue;
import hudson.slaves.RetentionStrategy;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import jenkins.model.Jenkins;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.junit.Rule;
import org.junit.Test;
import org.jvnet.hudson.test.JenkinsRule;

public class InstaboxLifecycleTest {
    @Rule
    public JenkinsRule jenkins = new JenkinsRule();

    private static final String SOURCE = "a".repeat(40);

    private InstaboxCloud cloud(int limit) {
        var profile = linuxProfile("universal", "/data/fixture-agent", 2, 4096, 15);
        return new InstaboxCloud(
                "fixture-cloud", "https://provider.invalid", "fixture-credential", limit, List.of(profile));
    }

    private void registerOffline(InstaboxAgent node) throws IOException {
        node.setRetentionStrategy(RetentionStrategy.NOOP);
        node.setLauncher(new hudson.slaves.JNLPLauncher());
        jenkins.jenkins.addNode(node);
    }

    private InstaboxAgent offlineNode(String name) throws Exception {
        var cloud = cloud(1);
        var node = new InstaboxAgent(name, cloud, cloud.getProfiles().getFirst());
        registerOffline(node);
        return node;
    }

    private static InstaboxBuildConfiguration admission(InstaboxCloud cloud, Map<String, ?> configuration) {
        return new InstaboxBuildConfiguration(cloud.name, "fixture-admission", 1, "SOURCE_SHA", SOURCE, configuration);
    }

    private WorkflowRun waitingBuild(InstaboxCloud cloud, Map<String, ?> configuration) throws Exception {
        var job = jenkins.createProject(WorkflowJob.class, "fixture-admission");
        String workflow = """
                {"repository":"example/site","branch":"fix/issue-45","pullRequest":123,"sourceSha":"%s"}
                """.formatted(SOURCE);
        job.addProperty(new ParametersDefinitionProperty(
                new StringParameterDefinition("SOURCE_SHA", SOURCE),
                new StringParameterDefinition("WORKFLOW_CONFIGURATION", workflow)));
        job.setDefinition(new CpsFlowDefinition("echo 'Ready to allocate'; sleep 120", true));
        var parameters = new ParametersAction(
                new StringParameterValue("SOURCE_SHA", SOURCE),
                new StringParameterValue("WORKFLOW_CONFIGURATION", workflow));
        var run = job.scheduleBuild2(0, parameters, admission(cloud, configuration))
                .getStartCondition()
                .get(30, TimeUnit.SECONDS);
        jenkins.waitForMessage("Ready to allocate", run);
        return run;
    }

    private InstaboxCloud submitCloudForm(InstaboxCloud cloud) throws Exception {
        try (var browser = jenkins.createWebClient()) {
            jenkins.submit(browser.goTo(cloud.getUrl() + "configure").getFormByName("config"));
        }
        return (InstaboxCloud) jenkins.jenkins.getCloud(cloud.name);
    }

    @Test
    public void provisionHonorsLabelCapAndPendingNodes() throws Exception {
        InstaboxCloud cloud = cloud(2);
        assertFalse(cloud.canProvision(cloudState(null)));
        assertTrue(cloud.provision(cloudState("unrelated"), 3).isEmpty());
        var planned = List.copyOf(cloud.provision(cloudState("fixture-linux"), 3));
        assertEquals(2, planned.size());
        assertTrue(cloud.provision(cloudState("fixture-linux"), 1).isEmpty());
        for (var future : planned) {
            var node = (InstaboxAgent) future.future.get();
            registerOffline(node);
            assertEquals(1, node.getNumExecutors());
        }
        assertTrue(cloud.provision(cloudState("fixture-linux"), 1).isEmpty());
        ((InstaboxAgent) jenkins.jenkins.getNodes().getFirst()).terminate();
        assertEquals(1, cloud.provision(cloudState("fixture-linux"), 1).size());
    }

    @Test
    public void removedNodeReleasesItsPendingSlotAtOnce() throws Exception {
        var cloud = cloud(1);
        jenkins.jenkins.clouds.add(cloud);
        var plan = cloud.provision(cloudState("fixture-linux"), 1).iterator().next();
        var node = (InstaboxAgent) plan.future.get();
        registerOffline(node);
        node.terminate();
        assertEquals(1, cloud.provision(cloudState("fixture-linux"), 1).size());
    }

    @Test
    public void idleTimeoutStartsWhenTheAgentConnectsRatherThanWhenItsMachineBoots() throws Exception {
        var node = offlineNode("instabox-fixture-slow-boot");
        node.markConnected();
        long now = System.currentTimeMillis();
        long launchStarted = now - 180_000;
        assertFalse(node.idleExpired(launchStarted, now));
        assertTrue(node.idleExpired(launchStarted, now + 61_000));
    }

    @Test
    public void anUnregisteredPlanCannotSendACreateRequest() throws Exception {
        var cloud = cloud(1);
        var plan = cloud.provision(cloudState("fixture-linux"), 1).iterator().next();
        var node = (InstaboxAgent) plan.future.get();
        var transport = new InstaboxClientTest.RecordingClient();
        transport.reply(503, "unexpected create");
        var api = new InstaboxClient(cloud.getEndpoint(), "fixture-credential", transport);
        assertThrows(IOException.class, () -> node.ensureMachine(api));
        assertTrue("Jenkins must own the saved request before a POST", transport.requests.isEmpty());
    }

    @Test
    public void agentLimitAcceptsFiftyAndCountsPendingAndRetiringAgents() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> cloud(51));
        assertThrows(IllegalArgumentException.class, () -> profile("build", "build", 51));
        var shared = new InstaboxCloud(
                "fixture-shared-limit",
                "https://provider.invalid",
                "fixture-credential",
                50,
                List.of(profile("build", "build", 50)));
        assertEquals(50, shared.getMaxAgents());
        assertEquals(50, shared.getProfiles().getFirst().getMaxAgents());
        String xml = Jenkins.XSTREAM2.toXML(shared);
        assertEquals(50, ((InstaboxCloud) Jenkins.XSTREAM2.fromXML(xml)).getMaxAgents());
        assertThrows(
                RuntimeException.class, () -> Jenkins.XSTREAM2.fromXML(xml.replace("<maxAgents>50", "<maxAgents>51")));
        String withoutProfiles = xml.replaceAll("(?s)<profiles[^>]*>.*?</profiles>", "");
        assertNotEquals(xml, withoutProfiles);
        assertThrows(RuntimeException.class, () -> Jenkins.XSTREAM2.fromXML(withoutProfiles));

        InstaboxCloud cloud = cloud(50);
        var planned = List.copyOf(cloud.provision(cloudState("fixture-linux"), 51));
        assertEquals(50, planned.size());
        assertTrue(cloud.provision(cloudState("fixture-linux"), 1).isEmpty());
        var retiring = (InstaboxAgent) planned.getFirst().future.get();
        registerOffline(retiring);
        retiring.requestRetirement();
        // A retiring node keeps its slot until cleanup removes it.
        assertTrue(cloud.provision(cloudState("fixture-linux"), 1).isEmpty());
        retiring.terminate();
        assertNull(jenkins.jenkins.getNode(retiring.getNodeName()));
        assertEquals(1, cloud.provision(cloudState("fixture-linux"), 2).size());
    }

    @Test
    public void creationOperationSurvivesReloadBeforeAgentPreparation() throws Exception {
        var node = offlineNode("instabox-fixture-restart");
        var transport = new InstaboxClientTest.RecordingClient();
        String id = "m_00000000000000000000000000";
        transport.reply(
                202, "{\"machineId\":\"" + id + "\",\"id\":\"op_00000000000000000000000000\",\"type\":\"create\"}");
        var api = new InstaboxClient("https://provider.invalid", "fixture-credential", transport);
        transport.reply(503, "temporarily unavailable");
        assertThrows(InstaboxClient.ApiException.class, () -> node.ensureMachine(api));
        assertEquals(id, node.getMachineId());
        assertFalse(node.isPrepared());
        jenkins.jenkins.reload();
        var restored = (InstaboxAgent) jenkins.jenkins.getNode(node.getNodeName());
        transport.reply(200, creationOperation(id, "running"));
        transport.reply(200, creationOperation(id, "succeeded"));
        transport.reply(200, machine(id, node.getNodeName()));
        // A late launcher callback from before reload must leave the operation to the registered node.
        assertNotSame(node, restored);
        assertThrows(IOException.class, () -> node.ensureMachine(api));
        assertEquals(2, transport.requests.size());
        assertEquals(id, restored.ensureMachine(api).id());
        restored.markUsed();
        transport.reply(200, machine(id, node.getNodeName()));
        assertEquals(id, restored.ensureMachine(api).id());
        assertEquals(
                List.of("POST", "GET", "GET", "GET", "GET", "GET"),
                transport.requests.stream().map(request -> request.method()).toList());
        assertTrue(transport.requests.subList(1, 4).stream()
                .allMatch(request -> request.uri().getPath().startsWith("/v1/operations/")));
        assertEquals(
                node.getNodeName(),
                transport
                        .requests
                        .getFirst()
                        .headers()
                        .firstValue("Idempotency-Key")
                        .orElseThrow());
    }

    @Test
    public void uncertainCreationReplaysTheSameIdempotentRequest() throws Exception {
        var node = offlineNode("instabox-fixture-uncertain");
        var transport = new InstaboxClientTest.RecordingClient();
        var api = new InstaboxClient("https://provider.invalid", "fixture-credential", transport);
        transport.reply(503, "unavailable");
        IOException failure = assertThrows(IOException.class, () -> node.ensureMachine(api));
        assertTrue(node.deferLaunchFailure(failure));
        assertFalse(node.isRetiring());
        jenkins.jenkins.reload();
        var restored = (InstaboxAgent) jenkins.jenkins.getNode(node.getNodeName());
        String id = "m_00000000000000000000000000";
        transport.reply(
                202, "{\"machineId\":\"" + id + "\",\"id\":\"op_00000000000000000000000000\",\"type\":\"create\"}");
        transport.reply(200, creationOperation(id, "succeeded"));
        assertEquals(id, restored.ensureMachine(api).id());
        assertEquals(
                List.of("POST", "POST", "GET"),
                transport.requests.stream().map(request -> request.method()).toList());
        assertEquals(
                transport.requests.get(0).headers().firstValue("Idempotency-Key"),
                transport.requests.get(1).headers().firstValue("Idempotency-Key"));
        assertEquals(
                InstaboxClientTest.readBody(transport.requests.get(0)),
                InstaboxClientTest.readBody(transport.requests.get(1)));
    }

    @Test
    public void failedCleanupKeepsPersistedOwnershipAndRejectsReuse() throws Exception {
        var node = offlineNode("instabox-fixture-cleanup");
        var transport = new InstaboxClientTest.RecordingClient();
        transport.reply(
                202,
                "{\"machineId\":\"m_00000000000000000000000000\",\"id\":\"op_00000000000000000000000000\",\"type\":\"create\"}");
        var api = new InstaboxClient("https://provider.invalid", "fixture-credential", transport);
        transport.reply(200, creationOperation("m_00000000000000000000000000", "succeeded"));
        node.ensureMachine(api);
        assertThrows(IOException.class, node::terminate); // Missing credential is a real cleanup failure.
        assertSame(node, jenkins.jenkins.getNode(node.getNodeName()));
        assertTrue(node.isRetiring());
        assertThrows(IOException.class, () -> node.ensureMachine(api));
        assertEquals(2, transport.requests.size());
    }

    @Test
    public void rejectedCreationReleasesTheNodeWithoutInventingAMachine() throws Exception {
        for (int status : List.of(400, 401, 402, 403, 422)) {
            var node = offlineNode("instabox-rejected-" + status);
            var transport = new InstaboxClientTest.RecordingClient();
            transport.reply(status, "rejected");
            var api = new InstaboxClient("https://provider.invalid", "fixture-credential", transport);
            assertThrows(InstaboxClient.ApiException.class, () -> node.ensureMachine(api));
            node.terminate();
            assertNull(jenkins.jenkins.getNode(node.getNodeName()));
            assertEquals(1, transport.requests.size());
        }
    }

    @Test
    public void capacityRefusalRetriesWithoutClaimingAnUncertainMachine() throws Exception {
        var refusals = Map.of(
                "instabox-fixture-windows-capacity", Map.entry(503, "{\"error\":{\"code\":\"no_capacity\"}}"),
                "instabox-fixture-start-limit", Map.entry(429, "{\"error\":{\"code\":\"rate_limited\"}}"));
        for (var refusal : refusals.entrySet()) {
            var node = offlineNode(refusal.getKey());
            var transport = new InstaboxClientTest.RecordingClient();
            var api = new InstaboxClient("https://provider.invalid", "fixture-credential", transport);
            int status = refusal.getValue().getKey();
            transport.reply(status, refusal.getValue().getValue());
            var failure = assertThrows(InstaboxClient.ApiException.class, () -> node.ensureMachine(api));
            assertTrue("Capacity can return before the deadline", node.deferLaunchFailure(failure));
            jenkins.jenkins.reload();
            var restored = (InstaboxAgent) jenkins.jenkins.getNode(node.getNodeName());
            // No credential exists here, so removal proves that no provider call was needed.
            restored.terminate();
            assertNull(jenkins.jenkins.getNode(node.getNodeName()));

            var uncertain = offlineNode(refusal.getKey() + "-uncertain");
            transport.reply(503, "original creation outcome unknown");
            assertThrows(InstaboxClient.ApiException.class, () -> uncertain.ensureMachine(api));
            transport.reply(status, refusal.getValue().getValue());
            assertThrows(InstaboxClient.ApiException.class, () -> uncertain.ensureMachine(api));
            assertThrows(IOException.class, uncertain::terminate);
            assertSame(uncertain, jenkins.jenkins.getNode(uncertain.getNodeName()));
        }
    }

    @Test
    public void ambiguousCapacityReplyRetainsOwnership() throws Exception {
        var replies = List.of(
                Map.entry(429, ""),
                Map.entry(429, "<html>proxy limit</html>"),
                Map.entry(429, "{\"error\":{\"code\":\"unknown_limit\"}}"),
                Map.entry(429, "{\"error\":{\"code\":\"no_capacity\"}}"),
                Map.entry(503, "{\"error\":\"no_capacity\"}"));
        for (int index = 0; index < replies.size(); index++) {
            var node = offlineNode("instabox-fixture-ambiguous-" + index);
            var transport = new InstaboxClientTest.RecordingClient();
            transport.reply(replies.get(index).getKey(), replies.get(index).getValue());
            var api = new InstaboxClient("https://provider.invalid", "fixture-credential", transport);
            assertThrows(InstaboxClient.ApiException.class, () -> node.ensureMachine(api));
            assertThrows(IOException.class, node::terminate);
            assertSame(node, jenkins.jenkins.getNode(node.getNodeName()));
        }
    }

    @Test
    public void rejectedReplayPreservesUncertainOwnershipAcrossRestart() throws Exception {
        for (int status : List.of(400, 401, 402, 403, 422)) {
            var node = offlineNode("instabox-uncertain-" + status);
            var transport = new InstaboxClientTest.RecordingClient();
            var api = new InstaboxClient("https://provider.invalid", "fixture-credential", transport);
            transport.reply(503, "original creation outcome unknown");
            assertThrows(InstaboxClient.ApiException.class, () -> node.ensureMachine(api));
            jenkins.jenkins.reload();
            var restored = (InstaboxAgent) jenkins.jenkins.getNode(node.getNodeName());
            transport.reply(status, "retry rejected");
            assertThrows(InstaboxClient.ApiException.class, () -> restored.ensureMachine(api));
            assertEquals(
                    transport.requests.getFirst().headers().firstValue("Idempotency-Key"),
                    transport.requests.getLast().headers().firstValue("Idempotency-Key"));
            assertNull(restored.getMachineId());
            jenkins.jenkins.reload();
            var retained = (InstaboxAgent) jenkins.jenkins.getNode(node.getNodeName());
            // Without credentials, cleanup cannot resolve the original request.
            assertThrows(IOException.class, retained::terminate);
            assertTrue(retained.isRetiring());
            assertSame(retained, jenkins.jenkins.getNode(node.getNodeName()));
            assertEquals(2, transport.requests.size());
        }
    }

    @Test
    public void configurationRoundTripPreservesCapacityAndCredentialReference() throws Exception {
        var profile = linuxProfile("ci@fixture-v1", "/data/fixture-agent", 4, 8192, 15);
        profile.setResizeDiskGiB(100);
        assertThrows(IllegalArgumentException.class, () -> profile.setResizeDiskGiB(20));
        var original = new InstaboxCloud(
                "fixture-cloud", "https://provider.invalid", "fixture-credential", 2, List.of(profile));
        jenkins.jenkins.clouds.add(original);
        submitCloudForm(original);
        jenkins.jenkins.save();
        jenkins.jenkins.reload();
        var restored = (InstaboxCloud) jenkins.jenkins.getCloud("fixture-cloud");
        var planned = List.copyOf(restored.provision(cloudState("fixture-linux"), 3));
        assertEquals(2, planned.size());
        assertEquals("fixture-credential", restored.getCredentialsId());
        var node = (InstaboxAgent) planned.getFirst().future.get();
        registerOffline(node);
        restored.getProfiles().getFirst().setResizeDiskGiB(120);
        jenkins.jenkins.reload();
        var retained = (InstaboxAgent) jenkins.jenkins.getNode(node.getNodeName());
        assertEquals(100, retained.getResizeDiskGiB());
        assertEquals("/data/fixture-agent", retained.getRemoteFS());
        assertEquals("java -version", retained.initializationCommand());
        var transport = new InstaboxClientTest.RecordingClient();
        String id = "m_00000000000000000000000000";
        transport.reply(
                202, "{\"machineId\":\"" + id + "\",\"id\":\"op_00000000000000000000000000\",\"type\":\"create\"}");
        transport.reply(200, creationOperation(id, "succeeded"));
        retained.ensureMachine(new InstaboxClient(restored.getEndpoint(), "fixture-credential", transport));
        var body = net.sf.json.JSONObject.fromObject(InstaboxClientTest.readBody(transport.requests.getFirst()));
        assertEquals("ci@fixture-v1", body.getString("templateId"));
        assertEquals(4, body.getInt("vcpus"));
        assertEquals(8192, body.getInt("memMiB"));
        assertFalse(body.containsKey("persistentDiskGiB"));
        assertFalse(body.containsKey("maxRunMinutes"));
        assertEquals(2400, body.getInt("deleteAfterSeconds"));
        assertEquals(
                "https://provider.invalid/v1/machines",
                transport.requests.getFirst().uri().toString());
        assertFalse(body.containsKey("credentialsId"));
        assertFalse(body.getBoolean("vault"));
        assertTrue(body.getJSONArray("secrets").isEmpty());
        assertTrue(body.getJSONArray("envSecrets").isEmpty());
    }

    @Test
    public void configuredRequestSurvivesRestartAndReplaysTheSameSnapshotAndSize() throws Exception {
        var cloud = configuredCloud("fixture-configured");
        jenkins.jenkins.clouds.add(cloud);
        var configuration = machineConfiguration(200);
        var run = waitingBuild(cloud, configuration);
        var admission = run.getAction(InstaboxBuildConfiguration.class);
        String name = admission.allocate(run);
        var node = (InstaboxAgent) jenkins.jenkins.getNode(name);
        node.setRetentionStrategy(RetentionStrategy.NOOP);
        node.setLauncher(new hudson.slaves.JNLPLauncher());
        assertEquals("", node.getLabelString());
        assertTrue(node.getAssignedLabels().contains(Label.get(name)));
        assertFalse(Label.get("fixture-linux").matches(node.getAssignedLabels()));
        assertEquals(name, admission.allocate(run));
        // A saved snapshot without its admission identity must never become a generic agent.
        rejectMissingFields(node, "requestId", "ownerId", "ownerTime");
        var conflict = admission(cloud, machineConfiguration(100));
        assertThrows(IllegalArgumentException.class, () -> cloud.provisionOwnedAgent(conflict, run));
        assertTrue(cloud.provision(cloudState("fixture-linux"), 1).isEmpty());
        assertEquals(1, jenkins.jenkins.getNodes().size());
        var transport = new InstaboxClientTest.RecordingClient();
        var api = new InstaboxClient("https://provider.invalid", "fixture-credential", transport);
        transport.reply(503, "uncertain create");
        assertThrows(IOException.class, () -> node.ensureMachine(api));
        jenkins.jenkins.save();
        jenkins.jenkins.reload();
        var restored = (InstaboxAgent) jenkins.jenkins.getNode(name);
        var build = jenkins.jenkins
                .getItemByFullName(run.getParent().getFullName(), WorkflowJob.class)
                .getBuildByNumber(run.getNumber());
        var resumed = build.getAction(InstaboxBuildConfiguration.class);
        assertEquals(name, resumed.allocate(build));
        assertEquals(200, restored.getResizeDiskGiB());
        String id = "m_00000000000000000000000000";
        transport.reply(
                202, "{\"machineId\":\"" + id + "\",\"id\":\"op_00000000000000000000000000\",\"type\":\"create\"}");
        transport.reply(200, creationOperation(id, "succeeded"));
        restored.ensureMachine(api);
        assertEquals(
                InstaboxClientTest.readBody(transport.requests.getFirst()),
                InstaboxClientTest.readBody(transport.requests.get(1)));
        assertEquals(
                transport.requests.getFirst().headers().firstValue("Idempotency-Key"),
                transport.requests.get(1).headers().firstValue("Idempotency-Key"));
        var body = net.sf.json.JSONObject.fromObject(InstaboxClientTest.readBody(transport.requests.getFirst()));
        assertEquals(configuration.get("snapshotId"), body.getString("snapshotId"));
        assertEquals(admission.getExpectedNodeName(), name);
        assertTrue(body.getString("name").matches("instabox-site-fix-issue-45-pr123-issue45-[a-f0-9]{16}"));
        assertEquals(restored.getMachineName(), body.getString("name"));
        assertEquals(
                name,
                transport
                        .requests
                        .getFirst()
                        .headers()
                        .firstValue("Idempotency-Key")
                        .orElseThrow());
        assertEquals(8, body.getInt("vcpus"));
        assertEquals(16384, body.getInt("memMiB"));
        assertFalse(body.containsKey("persistentDiskGiB"));
        restored.markUsed();
        assertThrows(IOException.class, () -> resumed.allocate(build));
        build.doStop();
        jenkins.waitForCompletion(build);
    }

    @Test
    public void retirementPersistsWhileCreationIsWaitingForTheProvider() throws Exception {
        var node = offlineNode("instabox-fixture-cancel-create");
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var transport = new InstaboxClientTest.RecordingClient() {
            @Override
            public <T> java.net.http.HttpResponse<T> send(
                    java.net.http.HttpRequest request, java.net.http.HttpResponse.BodyHandler<T> handler)
                    throws IOException, InterruptedException {
                if (request.method().equals("POST")) {
                    entered.countDown();
                    if (!release.await(30, java.util.concurrent.TimeUnit.SECONDS)) {
                        throw new IOException("Fixture create response was not released");
                    }
                }
                return super.send(request, handler);
            }
        };
        String id = "m_00000000000000000000000000";
        transport.reply(
                202, "{\"machineId\":\"" + id + "\",\"id\":\"op_00000000000000000000000000\",\"type\":\"create\"}");
        transport.reply(200, creationOperation(id, "succeeded"));
        var api = new InstaboxClient("https://provider.invalid", "fixture-credential", transport);
        try (var executor = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var creation = executor.submit(() -> node.ensureMachine(api));
            assertTrue(
                    "Creation did not reach the provider boundary",
                    entered.await(30, java.util.concurrent.TimeUnit.SECONDS));
            var retirement = executor.submit(() -> {
                node.requestRetirement();
                return null;
            });
            try {
                retirement.get(5, java.util.concurrent.TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
            var failure = assertThrows(
                    java.util.concurrent.ExecutionException.class,
                    () -> creation.get(30, java.util.concurrent.TimeUnit.SECONDS));
            assertTrue(failure.getCause() instanceof IOException);
        }
        assertTrue(node.isRetiring());
        assertEquals(id, node.getMachineId());
        jenkins.jenkins.reload();
        var restored = (InstaboxAgent) jenkins.jenkins.getNode(node.getNodeName());
        assertTrue(restored.isRetiring());
        assertEquals(id, restored.getMachineId());
        // A late SSH connection must fail before its channel can bring the retiring agent online.
        assertThrows(IOException.class, restored::markConnected);
        assertEquals(
                List.of("POST", "GET"),
                transport.requests.stream()
                        .map(java.net.http.HttpRequest::method)
                        .toList());
    }

    @Test
    public void configuredRequestRejectsInvalidAndUnauthorizedInputBeforeAllocatingANode() throws Exception {
        var cloud = cloud(1);
        cloud.getProfiles().getFirst().setResizeDiskGiB(200);
        jenkins.jenkins.clouds.add(cloud);
        var valid = new java.util.HashMap<String, Object>(machineConfiguration(200));
        valid.put("vcpus", 2);
        valid.put("memoryMiB", 4096);
        for (String field : valid.keySet()) {
            var missing = new java.util.HashMap<String, Object>(valid);
            missing.remove(field);
            assertThrows(IllegalArgumentException.class, () -> admission(cloud, missing));
            var absent = new java.util.HashMap<String, Object>(valid);
            absent.put(field, null);
            assertThrows(IllegalArgumentException.class, () -> admission(cloud, absent));
        }
        for (var change : List.<java.util.Map.Entry<String, Object>>of(
                java.util.Map.entry("schemaVersion", 2), java.util.Map.entry("schemaVersion", "1"),
                java.util.Map.entry("snapshotId", "latest"), java.util.Map.entry("snapshotId", "../other"),
                java.util.Map.entry("vcpus", 0), java.util.Map.entry("vcpus", 4),
                java.util.Map.entry("memoryMiB", 8192), java.util.Map.entry("diskGiB", 201),
                java.util.Map.entry("diskGiB", 19), java.util.Map.entry("diskGiB", "200"),
                java.util.Map.entry("diskGiB", true), java.util.Map.entry("diskGiB", 200.5),
                java.util.Map.entry("diskGiB", Long.MAX_VALUE), java.util.Map.entry("credentialsId", "other"))) {
            var invalid = new java.util.HashMap<String, Object>(valid);
            invalid.put(change.getKey(), change.getValue());
            assertThrows(IllegalArgumentException.class, () -> admission(cloud, invalid));
        }
        assertThrows(
                IllegalArgumentException.class,
                () -> new InstaboxBuildConfiguration(cloud.name, "", 1, "SOURCE_SHA", SOURCE, valid));
        assertEquals(valid, admission(cloud, valid).getConfiguration());
        assertTrue(jenkins.jenkins.getNodes().isEmpty());
        jenkins.jenkins.setSecurityRealm(jenkins.createDummySecurityRealm());
        jenkins.jenkins.setAuthorizationStrategy(new org.jvnet.hudson.test.MockAuthorizationStrategy()
                .grant(Jenkins.READ)
                .everywhere()
                .to("fixture-reader"));
        try (var ignored = hudson.security.ACL.as2(
                hudson.model.User.getById("fixture-reader", true).impersonate2())) {
            assertThrows(
                    org.springframework.security.access.AccessDeniedException.class, () -> admission(cloud, valid));
        }
        assertTrue(jenkins.jenkins.getNodes().isEmpty());
    }

    private static java.util.Map<String, Object> machineConfiguration(int diskGiB) {
        return java.util.Map.of(
                "schemaVersion",
                1,
                "snapshotId",
                "sn_00000000000000000000000000",
                "vcpus",
                8,
                "memoryMiB",
                16384,
                "diskGiB",
                diskGiB);
    }

    @Test
    public void configuredRequestsRequireUnambiguousExplicitProfileLimits() throws Exception {
        var multiple = new InstaboxCloud(
                "fixture-multiple",
                "https://provider.invalid",
                "fixture-credential",
                2,
                List.of(profile("build", "build", 0), profile("device", "device", 0)));
        var inherited = new InstaboxProfile(
                "default", "default", "ci", 0, 0, "/work/agent", "/work/tmp", "java", "java -version", 0, 15, 10, 300);
        var defaults = new InstaboxCloud(
                "fixture-defaults", "https://provider.invalid", "fixture-credential", 1, List.of(inherited));
        for (var cloud : List.of(multiple, defaults)) {
            jenkins.jenkins.clouds.add(cloud);
            assertThrows(IllegalArgumentException.class, () -> admission(cloud, machineConfiguration(20)));
        }
        assertTrue(jenkins.jenkins.getNodes().isEmpty());
    }

    @Test
    public void configuredRequestsSharePendingCapacityAndProfileFailureGates() throws Exception {
        var profile = profile("build", "build", 1);
        var cloud = new InstaboxCloud(
                "fixture-shared", "https://provider.invalid", "fixture-credential", 2, List.of(profile));
        jenkins.jenkins.clouds.add(cloud);
        var configuration = new java.util.HashMap<String, Object>(machineConfiguration(20));
        configuration.put("vcpus", 2);
        configuration.put("memoryMiB", 4096);
        var run = waitingBuild(cloud, configuration);
        var admission = run.getAction(InstaboxBuildConfiguration.class);
        var pending = List.copyOf(cloud.provision(cloudState("build"), 1));
        assertEquals(1, pending.size());
        assertThrows(InstaboxCloud.CapacityUnavailableException.class, () -> admission.allocate(run));
        // Persisting the pending allocation must not free a profile slot.
        var node = (InstaboxAgent) pending.getFirst().future.get();
        registerOffline(node);
        assertThrows(InstaboxCloud.CapacityUnavailableException.class, () -> admission.allocate(run));
        cloud.recordConfigurationFailure(node, "initialization command");
        node.terminate();
        assertThrows(IOException.class, () -> admission.allocate(run));
        assertTrue(jenkins.jenkins.getNodes().isEmpty());
        assertTrue(cloud.provision(cloudState("build"), 1).isEmpty());
        run.doStop();
        jenkins.waitForCompletion(run);
    }

    @Test
    public void savedWindowsResizeRemainsReadableButCannotAllocate() {
        var windows =
                InstaboxCloudConfigurationTest.windowsProfile("windows-build", "C:\\Build Files\\Jenkins", 4, 8192);
        var cloud = new InstaboxCloud("saved-cloud", "https://provider.invalid", "fixture", 1, List.of(windows));
        var xml = Jenkins.XSTREAM2.toXML(cloud).replace("<resizeDiskGiB>0", "<resizeDiskGiB>100");
        var saved = (InstaboxCloud) Jenkins.XSTREAM2.fromXML(xml);
        assertEquals(100, saved.getProfiles().getFirst().getResizeDiskGiB());
        assertFalse(saved.canProvision(cloudState("windows-build")));
        assertThrows(IllegalArgumentException.class, () -> saved.profileForReservation("windows-build"));
    }

    @Test
    public void macReservationRequiresDedicatedTemplateAndNeverAcceptsAMinimumLease() {
        var mac = new InstaboxProfile(
                "apple",
                "fixture-mac",
                "macos@2026.1",
                0,
                0,
                "/tmp/agent",
                "/tmp/job-temp",
                "java",
                "java -version",
                1,
                60,
                10,
                60);
        assertFalse(mac.supportsNativeAgent());
        mac.setMacPerMinute(true);
        var cloud = new InstaboxCloud("test", "https://provider.invalid", "fixture", 1, List.of(mac));
        assertEquals(mac, cloud.profileForReservation("fixture-mac"));
        assertThrows(IllegalArgumentException.class, () -> cloud.profileForReservation("fixture-mac || linux"));
        var restored = (InstaboxCloud) Jenkins.XSTREAM2.fromXML(Jenkins.XSTREAM2.toXML(cloud));
        assertTrue(restored.profileForReservation("fixture-mac").isMacPerMinute());
        assertTrue(restored.provision(cloudState("fixture-mac"), 1).isEmpty());
        assertFalse(cloud.canProvision(cloudState("fixture-mac")));
        assertThrows(IllegalArgumentException.class, () -> mac.setResizeDiskGiB(100));
        assertThrows(
                IllegalArgumentException.class,
                () -> profile("linux", "linux", 1).setMacPerMinute(true));
        var request = net.sf.json.JSONObject.fromObject(
                InstaboxClient.createRequest("fixture-mac", mac.getTemplate(), 0, 0, 60, 600));
        assertTrue(request.getBoolean("macPerMinute"));
        assertFalse(request.containsKey("acceptMinimumLease"));
        assertFalse(request.getBoolean("vault"));
        assertEquals(5100, request.getInt("deleteAfterSeconds"));
    }

    @Test
    public void savedMacProfileRemainsReadableButCannotAllocate() {
        var xml = Jenkins.XSTREAM2.toXML(configuredCloud("saved-cloud"));
        var saved = (InstaboxCloud) Jenkins.XSTREAM2.fromXML(xml.replace("fixture-linux", "shared instabox-macos"));
        assertEquals("shared instabox-macos", saved.getProfiles().getFirst().getLabels());
        assertFalse(saved.canProvision(cloudState("shared")));
        assertTrue(saved.provision(cloudState("instabox-macos"), 1).isEmpty());
        assertThrows(IllegalArgumentException.class, () -> saved.profileForReservation("shared"));
        var machine = InstaboxMachineConfiguration.fromMap(Map.of(
                "schemaVersion",
                1,
                "snapshotId",
                "sn_" + "a".repeat(26),
                "vcpus",
                2,
                "memoryMiB",
                4096,
                "diskGiB",
                20));
        assertThrows(IllegalArgumentException.class, () -> saved.profileForConfiguration(machine));
        assertTrue(jenkins.jenkins.getNodes().isEmpty());
    }

    @Test
    public void profileLabelsRespectProviderEligibilityAndSharedCapacity() throws Exception {
        var cloud = new InstaboxCloud(
                "fixture-profiles",
                "https://provider.invalid",
                "fixture-credential",
                2,
                List.of(
                        profile("build", "cloud instabox linux android-build small", 1),
                        profile("device", "cloud instabox android-device medium", 0)));
        assertFalse(cloud.canProvision(cloudState("android-build && local")));
        assertFalse(cloud.canProvision(cloudState("ios-build && cloud")));
        var builds = List.copyOf(cloud.provision(cloudState("android-build && (cloud || local)"), 3));
        assertEquals(1, builds.size());
        var build = (InstaboxAgent) builds.getFirst().future.get();
        assertTrue(Label.get("android-build && cloud && !local").matches(build.getAssignedLabels()));
        assertEquals("build", build.getProfileName());
        // The first matching profile is full. A broad expression must not spill into the device profile.
        assertTrue(cloud.provision(cloudState("cloud"), 1).isEmpty());
        assertEquals(
                1, cloud.provision(cloudState("android-device && cloud"), 3).size());
        assertTrue(cloud.provision(cloudState("android-device && cloud"), 1).isEmpty());
        assertEquals("/work/fixture-agent", build.getRemoteFS());
        registerOffline(build);
        assertFalse(build.runtimeExpired(Long.MAX_VALUE));
        build.markConnected();
        assertTrue(build.runtimeExpired(Long.MAX_VALUE));
    }

    @Test
    public void persistedProfilesAndLaunchSettingsSurviveFormSubmission() throws Exception {
        var original = new InstaboxCloud(
                "fixture-form",
                "https://provider.invalid",
                "fixture-credential",
                2,
                List.of(profile("build", "cloud android-build", 1), profile("device", "cloud android-device", 0)));
        original.getProfiles().getFirst().setResizeDiskGiB(100);
        for (int invalid : new int[] {-1, 20, 1025}) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> original.getProfiles().getFirst().setResizeDiskGiB(invalid));
        }
        jenkins.jenkins.clouds.add(original);
        var submitted = submitCloudForm(original);
        jenkins.jenkins.save();
        jenkins.jenkins.reload();
        var restored = (InstaboxCloud) jenkins.jenkins.getCloud(submitted.name);
        assertEquals(2, restored.getProfiles().size());
        var build = (InstaboxAgent) restored.provision(cloudState("cloud && android-build"), 1)
                .iterator()
                .next()
                .future
                .get();
        assertEquals(100, build.getResizeDiskGiB());
        assertEquals(0, restored.getProfiles().get(1).getResizeDiskGiB());
        assertEquals(
                "mkdir -p '/work/fixture-agent' '/work/fixture-tmp' && chmod 700 '/work/fixture-agent' '/work/fixture-tmp'",
                InstaboxLauncher.prepareCommand(build));
        assertEquals(
                "cd '/work/fixture-agent' && export TMPDIR='/work/fixture-tmp' && exec '/opt/jdk/bin/java'"
                        + " -Djava.io.tmpdir='/work/fixture-tmp' -jar agent.jar -workDir '/work/fixture-agent'",
                InstaboxLauncher.launchCommand(build));
    }

    @Test
    public void rejectedProfileBacksOffWithoutBlockingOtherProfiles() throws Exception {
        var cloud = new InstaboxCloud(
                "fixture-backoff",
                "https://provider.invalid",
                "fixture-credential",
                2,
                List.of(profile("build", "cloud android-build", 0), profile("device", "cloud android-device", 0)));
        jenkins.jenkins.clouds.add(cloud);
        var node = new InstaboxAgent(
                "instabox-fixture-rejected", cloud, cloud.getProfiles().getFirst());
        registerOffline(node);
        var transport = new InstaboxClientTest.RecordingClient();
        transport.reply(403, "private provider response");
        assertThrows(
                InstaboxClient.ApiException.class,
                () -> node.ensureMachine(
                        new InstaboxClient("https://provider.invalid", "fixture-credential", transport)));
        node.terminate();
        assertTrue(cloud.provision(cloudState("android-build"), 1).isEmpty());
        assertEquals(1, cloud.provision(cloudState("android-device"), 1).size());
        assertTrue(cloud.getProvisioningProblem().contains("HTTP 403"));
        assertFalse(cloud.getProvisioningProblem().contains("private provider response"));
    }

    @Test
    public void rejectionAfterUncertainCreationRetainsOwnership() throws Exception {
        var cloud = cloud(2);
        jenkins.jenkins.clouds.add(cloud);
        var node = new InstaboxAgent(
                "instabox-fixture-uncertain-auth", cloud, cloud.getProfiles().getFirst());
        registerOffline(node);
        var transport = new InstaboxClientTest.RecordingClient();
        var api = new InstaboxClient("https://provider.invalid", "fixture-credential", transport);
        transport.reply(503, "unknown outcome");
        assertThrows(IOException.class, () -> node.ensureMachine(api));
        transport.reply(401, "key revoked after original request");
        assertThrows(IOException.class, () -> node.ensureMachine(api));
        assertTrue(cloud.getProvisioningProblem().contains("HTTP 401"));
        assertTrue(cloud.provision(cloudState("fixture-linux"), 1).isEmpty());
        assertThrows(IOException.class, node::terminate);
        assertSame(node, jenkins.jenkins.getNode(node.getNodeName()));
    }

    @Test
    public void failedPreparationStopsReprovisioningUntilConfigurationIsSaved() throws Exception {
        var cloud = new InstaboxCloud(
                "fixture-preparation",
                "https://provider.invalid",
                "fixture-credential",
                2,
                List.of(profile("build", "cloud android-build", 0), profile("device", "cloud android-device", 0)));
        jenkins.jenkins.clouds.add(cloud);
        var node = new InstaboxAgent(
                "instabox-fixture-preparation", cloud, cloud.getProfiles().getFirst());
        registerOffline(node);
        cloud.recordConfigurationFailure(node, "initialization command");
        assertTrue(cloud.provision(cloudState("android-build"), 1).isEmpty());
        // A concurrent launch succeeding or reporting a transient error must not lift the block.
        cloud.clearFailure("build");
        cloud.recordLaunchFailure("build", "SSH connection");
        assertTrue(cloud.provision(cloudState("android-build"), 1).isEmpty());
        assertTrue(cloud.getProvisioningProblem().contains("automatic provisioning stopped"));
        assertEquals(1, cloud.provision(cloudState("android-device"), 1).size());
        var replacement = submitCloudForm(cloud);
        assertEquals("", replacement.getProvisioningProblem());
        assertEquals(1, replacement.provision(cloudState("android-build"), 1).size());
        var correctedProfile = new InstaboxProfile(
                "build",
                "cloud android-build",
                "ci@2026-01-01.1",
                2,
                4096,
                "/work/fixture-agent",
                "/work/fixture-tmp",
                "/opt/jdk/bin/java",
                "java -version && true",
                0,
                15,
                10,
                300);
        var corrected = new InstaboxCloud(
                cloud.name, cloud.getEndpoint(), cloud.getCredentialsId(), 2, List.of(correctedProfile));
        corrected.recordConfigurationFailure(node, "initialization command");
        assertEquals("", corrected.getProvisioningProblem());
        assertEquals(1, corrected.provision(cloudState("android-build"), 1).size());
    }

    @Test
    public void restartRequiresTheSavedProfileAndCreationIdentity() throws Exception {
        var node = offlineNode("instabox-fixture-restart");
        var transport = new InstaboxClientTest.RecordingClient();
        transport.reply(503, "unknown outcome");
        var api = new InstaboxClient("https://provider.invalid", "fixture-credential", transport);
        assertThrows(IOException.class, () -> node.ensureMachine(api));
        rejectMissingFields(node, "profileName", "machineName", "createRequest");
        assertEquals(1, transport.requests.size());
    }

    private static void rejectMissingFields(InstaboxAgent node, String... fields) {
        String xml = Jenkins.XSTREAM2.toXML(node);
        for (String field : fields) {
            String missing = xml.replaceAll("(?s)<" + field + ">.*?</" + field + ">", "");
            assertNotEquals(xml, missing);
            assertThrows(field, RuntimeException.class, () -> Jenkins.XSTREAM2.fromXML(missing));
        }
    }

    private static String creationOperation(String machineId, String state) {
        return "{\"id\":\"op_00000000000000000000000000\",\"machineId\":\"" + machineId
                + "\",\"type\":\"create\",\"state\":\"" + state + "\"}";
    }

    private static String machine(String id, String name) {
        return "{\"id\":\"" + id + "\",\"name\":\"" + name + "\",\"state\":\"running\",\"runtime\":{\"ready\":true}}";
    }
}
