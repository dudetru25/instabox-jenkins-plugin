package io.jenkins.plugins.instabox;

import static org.junit.Assert.*;

import hudson.model.Label;
import hudson.slaves.RetentionStrategy;
import java.io.IOException;
import java.util.List;
import jenkins.model.Jenkins;
import org.junit.Rule;
import org.junit.Test;
import org.jvnet.hudson.test.JenkinsRule;

public class InstaboxLifecycleTest {
    @Rule public JenkinsRule jenkins = new JenkinsRule();

    private InstaboxCloud cloud(int limit) {
        return new InstaboxCloud("fixture-cloud", "https://provider.invalid", "fixture-credential", "fixture-linux",
                "universal", "/data/fixture-agent", "java -version", limit, 2, 4096, 20, 15);
    }

    @Test public void provisionHonorsLabelCapAndPendingNodes() throws Exception {
        InstaboxCloud cloud = cloud(2);
        assertFalse(cloud.canProvision((Label) null));
        assertTrue(cloud.provision(Label.get("unrelated"), 3).isEmpty());
        var planned = List.copyOf(cloud.provision(Label.get("fixture-linux"), 3));
        assertEquals(2, planned.size());
        assertTrue(cloud.provision(Label.get("fixture-linux"), 1).isEmpty());
        for (var future : planned) {
            var node = (InstaboxAgent) future.future.get();
            node.setRetentionStrategy(RetentionStrategy.NOOP);
            node.setLauncher(new hudson.slaves.JNLPLauncher());
            jenkins.jenkins.addNode(node);
            assertEquals(1, node.getNumExecutors());
        }
        assertTrue(cloud.provision(Label.get("fixture-linux"), 1).isEmpty());
        ((InstaboxAgent) jenkins.jenkins.getNodes().getFirst()).terminate();
        assertEquals(1, cloud.provision(Label.get("fixture-linux"), 1).size());
    }

    @Test public void creationOperationSurvivesReloadBeforeAgentPreparation() throws Exception {
        var node = new InstaboxAgent("instabox-fixture-restart", cloud(1));
        node.setRetentionStrategy(RetentionStrategy.NOOP);
            node.setLauncher(new hudson.slaves.JNLPLauncher());
        jenkins.jenkins.addNode(node);
        var transport = new InstaboxClientTest.RecordingClient();
        String id = "m_00000000000000000000000000";
        transport.reply(202, "{\"machineId\":\"" + id + "\",\"id\":\"op_00000000000000000000000000\",\"type\":\"create\"}");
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
        assertEquals(id, restored.ensureMachine(api).id());
        restored.markUsed();
        transport.reply(200, machine(id, node.getNodeName()));
        assertEquals(id, restored.ensureMachine(api).id());
        assertEquals(List.of("POST", "GET", "GET", "GET", "GET", "GET"), transport.requests.stream().map(request -> request.method()).toList());
        assertTrue(transport.requests.subList(1, 4).stream().allMatch(request -> request.uri().getPath().startsWith("/v1/operations/")));
        assertEquals(node.getNodeName(), transport.requests.getFirst().headers().firstValue("Idempotency-Key").orElseThrow());
    }

    @Test public void uncertainCreationReplaysTheSameIdempotentRequest() throws Exception {
        var node = new InstaboxAgent("instabox-fixture-uncertain", cloud(1));
        node.setRetentionStrategy(RetentionStrategy.NOOP);
            node.setLauncher(new hudson.slaves.JNLPLauncher());
        jenkins.jenkins.addNode(node);
        var transport = new InstaboxClientTest.RecordingClient();
        var api = new InstaboxClient("https://provider.invalid", "fixture-credential", transport);
        transport.reply(503, "unavailable");
        assertThrows(IOException.class, () -> node.ensureMachine(api));
        jenkins.jenkins.reload();
        var restored = (InstaboxAgent) jenkins.jenkins.getNode(node.getNodeName());
        String id = "m_00000000000000000000000000";
        transport.reply(202, "{\"machineId\":\"" + id + "\",\"id\":\"op_00000000000000000000000000\",\"type\":\"create\"}");
        transport.reply(200, creationOperation(id, "succeeded"));
        assertEquals(id, restored.ensureMachine(api).id());
        assertEquals(List.of("POST", "POST", "GET"), transport.requests.stream().map(request -> request.method()).toList());
        assertEquals(transport.requests.get(0).headers().firstValue("Idempotency-Key"),
                transport.requests.get(1).headers().firstValue("Idempotency-Key"));
    }

    @Test public void failedCleanupKeepsPersistedOwnershipAndRejectsReuse() throws Exception {
        var node = new InstaboxAgent("instabox-fixture-cleanup", cloud(1));
        node.setRetentionStrategy(RetentionStrategy.NOOP);
            node.setLauncher(new hudson.slaves.JNLPLauncher());
        jenkins.jenkins.addNode(node);
        var transport = new InstaboxClientTest.RecordingClient();
        transport.reply(202, "{\"machineId\":\"m_00000000000000000000000000\",\"id\":\"op_00000000000000000000000000\",\"type\":\"create\"}");
        var api = new InstaboxClient("https://provider.invalid", "fixture-credential", transport);
        transport.reply(200, creationOperation("m_00000000000000000000000000", "succeeded"));
        node.ensureMachine(api);
        assertThrows(IOException.class, node::terminate); // Missing credential is a real cleanup failure.
        assertSame(node, jenkins.jenkins.getNode(node.getNodeName()));
        assertTrue(node.isRetiring());
        assertThrows(IOException.class, () -> node.ensureMachine(api));
        assertEquals(2, transport.requests.size());
    }

    @Test public void rejectedCreationReleasesTheNodeWithoutInventingAMachine() throws Exception {
        for (int status : List.of(400, 401, 403, 422)) {
            var node = new InstaboxAgent("instabox-rejected-" + status, cloud(1));
            node.setRetentionStrategy(RetentionStrategy.NOOP);
            node.setLauncher(new hudson.slaves.JNLPLauncher());
            jenkins.jenkins.addNode(node);
            var transport = new InstaboxClientTest.RecordingClient();
            transport.reply(status, "rejected");
            var api = new InstaboxClient("https://provider.invalid", "fixture-credential", transport);
            assertThrows(InstaboxClient.ApiException.class, () -> node.ensureMachine(api));
            node.terminate();
            assertNull(jenkins.jenkins.getNode(node.getNodeName()));
            assertEquals(1, transport.requests.size());
        }
    }

    @Test public void rejectedReplayPreservesUncertainOwnershipAcrossRestart() throws Exception {
        for (int status : List.of(400, 401, 403, 422)) {
            var node = new InstaboxAgent("instabox-uncertain-" + status, cloud(1));
            node.setRetentionStrategy(RetentionStrategy.NOOP);
            node.setLauncher(new hudson.slaves.JNLPLauncher());
            jenkins.jenkins.addNode(node);
            var transport = new InstaboxClientTest.RecordingClient();
            var api = new InstaboxClient("https://provider.invalid", "fixture-credential", transport);
            transport.reply(503, "original creation outcome unknown");
            assertThrows(InstaboxClient.ApiException.class, () -> node.ensureMachine(api));
            jenkins.jenkins.reload();
            var restored = (InstaboxAgent) jenkins.jenkins.getNode(node.getNodeName());
            transport.reply(status, "retry rejected");
            assertThrows(InstaboxClient.ApiException.class, () -> restored.ensureMachine(api));
            assertEquals(transport.requests.getFirst().headers().firstValue("Idempotency-Key"),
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

    @Test public void configurationRoundTripPreservesCapacityAndCredentialReference() throws Exception {
        InstaboxCloud original = new InstaboxCloud("fixture-cloud", "https://provider.invalid", "fixture-credential",
                "fixture-linux", "ci@fixture-v1", "/data/fixture-agent", "java -version", 2, 4, 8192, 20, 15);
        original.setResizeDiskGiB(100);
        assertThrows(IllegalArgumentException.class, () -> original.setResizeDiskGiB(20));
        jenkins.jenkins.clouds.add(original);
        jenkins.configRoundtrip(original);
        jenkins.jenkins.save();
        jenkins.jenkins.reload();
        var restored = (InstaboxCloud) jenkins.jenkins.getCloud("fixture-cloud");
        var planned = List.copyOf(restored.provision(Label.get("fixture-linux"), 3));
        assertEquals(2, planned.size());
        assertEquals("fixture-credential", restored.getCredentialsId());
        var node = (InstaboxAgent) planned.getFirst().future.get();
        node.setRetentionStrategy(RetentionStrategy.NOOP);
        node.setLauncher(new hudson.slaves.JNLPLauncher());
        jenkins.jenkins.addNode(node);
        restored.setResizeDiskGiB(120);
        jenkins.jenkins.reload();
        var retained = (InstaboxAgent) jenkins.jenkins.getNode(node.getNodeName());
        assertEquals(100, retained.getResizeDiskGiB());
        assertEquals("/data/fixture-agent", retained.getRemoteFS());
        assertEquals("java -version", retained.initializationCommand());
        var transport = new InstaboxClientTest.RecordingClient();
        String id = "m_00000000000000000000000000";
        transport.reply(202, "{\"machineId\":\"" + id + "\",\"id\":\"op_00000000000000000000000000\",\"type\":\"create\"}");
        transport.reply(200, creationOperation(id, "succeeded"));
        retained.ensureMachine(new InstaboxClient(restored.getEndpoint(), "fixture-credential", transport));
        var body = net.sf.json.JSONObject.fromObject(InstaboxClientTest.readBody(transport.requests.getFirst()));
        assertEquals("ci@fixture-v1", body.getString("templateId"));
        assertEquals(4, body.getInt("vcpus"));
        assertEquals(8192, body.getInt("memMiB"));
        assertEquals(20, body.getInt("persistentDiskGiB"));
        assertEquals(15, body.getInt("maxRunMinutes"));
        assertEquals("https://provider.invalid/v1/machines", transport.requests.getFirst().uri().toString());
        assertFalse(body.containsKey("credentialsId"));
        assertFalse(body.getBoolean("vault"));
        assertTrue(body.getJSONArray("secrets").isEmpty());
        assertTrue(body.getJSONArray("envSecrets").isEmpty());
    }

    @Test public void invalidProviderConfigurationIsRejectedBeforeProvisioning() {
        for (String endpoint : List.of("http://provider.invalid", "https://user:password@provider.invalid",
                "https://provider.invalid/path", "https://provider.invalid/?token=secret", "https://provider.invalid/#fragment",
                "https://provider.invalid:0", "https://provider.invalid:65536")) {
            assertThrows(IllegalArgumentException.class, () -> new InstaboxCloud("fixture", endpoint,
                    "fixture", "fixture", "ci", "/data/fixture", "true", 1, 2, 4096, 20, 15));
        }
        for (String template : List.of("", "ci template", "ci/other", "CI", "ci;id", "a".repeat(129))) {
            assertThrows(IllegalArgumentException.class, () -> new InstaboxCloud("fixture", "https://provider.invalid",
                    "fixture", "fixture", template, "/data/fixture", "true", 1, 2, 4096, 20, 15));
        }
    }

    @Test public void configuredRequestSurvivesRestartAndReplaysTheSameSnapshotAndSize() throws Exception {
        var cloud = new InstaboxCloud("fixture-configured", "https://provider.invalid", "fixture-credential",
                "fixture-linux", "ci", "/data/fixture-agent", "java -version", 1, 8, 16384, 20, 60);
        cloud.setResizeDiskGiB(200);
        jenkins.jenkins.clouds.add(cloud);
        var configuration = machineConfiguration(200);
        String name = cloud.provisionConfiguredAgent("fixture-admission", configuration);
        var node = (InstaboxAgent) jenkins.jenkins.getNode(name);
        node.setRetentionStrategy(RetentionStrategy.NOOP);
        node.setLauncher(new hudson.slaves.JNLPLauncher());
        assertEquals("", node.getLabelString());
        assertTrue(node.getAssignedLabels().contains(Label.get(name)));
        assertFalse(Label.get("fixture-linux").matches(node.getAssignedLabels()));
        assertEquals(name, cloud.provisionConfiguredAgent("fixture-admission", configuration));
        assertThrows(IllegalArgumentException.class,
                () -> cloud.provisionConfiguredAgent("fixture-admission", machineConfiguration(100)));
        assertThrows(InstaboxCloud.CapacityUnavailableException.class,
                () -> cloud.provisionConfiguredAgent("fixture-second-admission", configuration));
        assertTrue(cloud.provision(Label.get("fixture-linux"), 1).isEmpty());
        assertEquals(1, jenkins.jenkins.getNodes().size());
        var transport = new InstaboxClientTest.RecordingClient();
        var api = new InstaboxClient("https://provider.invalid", "fixture-credential", transport);
        transport.reply(503, "uncertain create");
        assertThrows(IOException.class, () -> node.ensureMachine(api));
        jenkins.jenkins.save();
        jenkins.jenkins.reload();
        var restoredCloud = (InstaboxCloud) jenkins.jenkins.getCloud(cloud.name);
        var restored = (InstaboxAgent) jenkins.jenkins.getNode(name);
        assertEquals(name, restoredCloud.provisionConfiguredAgent("fixture-admission", configuration));
        assertEquals(200, restored.getResizeDiskGiB());
        String id = "m_00000000000000000000000000";
        transport.reply(202, "{\"machineId\":\"" + id + "\",\"id\":\"op_00000000000000000000000000\",\"type\":\"create\"}");
        transport.reply(200, creationOperation(id, "succeeded"));
        restored.ensureMachine(api);
        assertEquals(InstaboxClientTest.readBody(transport.requests.getFirst()), InstaboxClientTest.readBody(transport.requests.get(1)));
        assertEquals(transport.requests.getFirst().headers().firstValue("Idempotency-Key"),
                transport.requests.get(1).headers().firstValue("Idempotency-Key"));
        var body = net.sf.json.JSONObject.fromObject(InstaboxClientTest.readBody(transport.requests.getFirst()));
        assertEquals(configuration.get("snapshotId"), body.getString("snapshotId"));
        assertEquals(8, body.getInt("vcpus"));
        assertEquals(16384, body.getInt("memMiB"));
        assertFalse(body.containsKey("persistentDiskGiB"));
        restored.markUsed();
        assertThrows(IOException.class, () -> restoredCloud.provisionConfiguredAgent("fixture-admission", configuration));
    }

    @Test public void retirementPersistsWhileCreationIsWaitingForTheProvider() throws Exception {
        var node = new InstaboxAgent("instabox-fixture-cancel-create", cloud(1));
        node.setRetentionStrategy(RetentionStrategy.NOOP);
        node.setLauncher(new hudson.slaves.JNLPLauncher());
        jenkins.jenkins.addNode(node);
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var transport = new InstaboxClientTest.RecordingClient() {
            @Override public <T> java.net.http.HttpResponse<T> send(java.net.http.HttpRequest request,
                    java.net.http.HttpResponse.BodyHandler<T> handler) throws IOException, InterruptedException {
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
        transport.reply(202, "{\"machineId\":\"" + id + "\",\"id\":\"op_00000000000000000000000000\",\"type\":\"create\"}");
        transport.reply(200, creationOperation(id, "succeeded"));
        var api = new InstaboxClient("https://provider.invalid", "fixture-credential", transport);
        try (var executor = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var creation = executor.submit(() -> node.ensureMachine(api));
            assertTrue("Creation did not reach the provider boundary", entered.await(30, java.util.concurrent.TimeUnit.SECONDS));
            var retirement = executor.submit(() -> { node.requestRetirement(); return null; });
            try {
                retirement.get(5, java.util.concurrent.TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
            var failure = assertThrows(java.util.concurrent.ExecutionException.class,
                    () -> creation.get(30, java.util.concurrent.TimeUnit.SECONDS));
            assertTrue(failure.getCause() instanceof IOException);
        }
        assertTrue(node.isRetiring());
        assertEquals(id, node.getMachineId());
        jenkins.jenkins.reload();
        var restored = (InstaboxAgent) jenkins.jenkins.getNode(node.getNodeName());
        assertTrue(restored.isRetiring());
        assertEquals(id, restored.getMachineId());
        assertEquals(List.of("POST", "GET"), transport.requests.stream().map(java.net.http.HttpRequest::method).toList());
    }

    @Test public void configuredRequestRejectsInvalidAndUnauthorizedInputBeforeAllocatingANode() throws Exception {
        var cloud = cloud(1);
        cloud.setResizeDiskGiB(200);
        var valid = new java.util.HashMap<String, Object>(machineConfiguration(200));
        valid.put("vcpus", 2);
        valid.put("memoryMiB", 4096);
        for (String field : valid.keySet()) {
            var missing = new java.util.HashMap<String, Object>(valid);
            missing.remove(field);
            assertThrows(IllegalArgumentException.class, () -> cloud.provisionConfiguredAgent("fixture-input", missing));
            var absent = new java.util.HashMap<String, Object>(valid);
            absent.put(field, null);
            assertThrows(IllegalArgumentException.class, () -> cloud.provisionConfiguredAgent("fixture-input", absent));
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
            assertThrows(IllegalArgumentException.class, () -> cloud.provisionConfiguredAgent("fixture-input", invalid));
        }
        assertThrows(IllegalArgumentException.class, () -> cloud.provisionConfiguredAgent("", valid));
        assertTrue(jenkins.jenkins.getNodes().isEmpty());
        jenkins.jenkins.setSecurityRealm(jenkins.createDummySecurityRealm());
        jenkins.jenkins.setAuthorizationStrategy(new org.jvnet.hudson.test.MockAuthorizationStrategy()
                .grant(Jenkins.READ).everywhere().to("fixture-reader"));
        try (var ignored = hudson.security.ACL.as2(hudson.model.User.getById("fixture-reader", true).impersonate2())) {
            assertThrows(org.springframework.security.access.AccessDeniedException.class,
                    () -> cloud.provisionConfiguredAgent("fixture-input", valid));
            assertThrows(org.springframework.security.access.AccessDeniedException.class,
                    () -> new InstaboxBuildConfiguration(cloud.name, "fixture/check", 1,
                            "SOURCE_SHA", "a".repeat(40), valid));
        }
        assertTrue(jenkins.jenkins.getNodes().isEmpty());
    }

    private static java.util.Map<String, Object> machineConfiguration(int diskGiB) {
        return java.util.Map.of("schemaVersion", 1, "snapshotId", "sn_00000000000000000000000000",
                "vcpus", 8, "memoryMiB", 16384, "diskGiB", diskGiB);
    }

    private static String creationOperation(String machineId, String state) {
        return "{\"id\":\"op_00000000000000000000000000\",\"machineId\":\"" + machineId
                + "\",\"type\":\"create\",\"state\":\"" + state + "\"}";
    }

    private static String machine(String id, String name) {
        return "{\"id\":\"" + id + "\",\"name\":\"" + name
                + "\",\"state\":\"running\",\"runtime\":{\"ready\":true}}";
    }
}
