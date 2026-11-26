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
    @Rule
    public JenkinsRule jenkins = new JenkinsRule();

    private InstaboxCloud cloud(int limit) {
        return new InstaboxCloud(
                "fixture-cloud",
                "https://provider.invalid",
                "fixture-credential",
                "fixture-linux",
                "universal",
                "/data/fixture-agent",
                "java -version",
                limit,
                2,
                4096,
                20,
                15);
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

    @Test
    public void agentLimitAcceptsFiftyAndCountsPendingAndRetiringAgents() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> cloud(51));
        assertThrows(IllegalArgumentException.class, () -> profile("build", "build", 51));
        assertThrows(
                IllegalArgumentException.class,
                () -> new InstaboxCloud(
                        "fixture-over",
                        "https://provider.invalid",
                        "fixture-credential",
                        51,
                        List.of(profile("build", "build", 0))));
        var shared = new InstaboxCloud(
                "fixture-shared-limit",
                "https://provider.invalid",
                "fixture-credential",
                50,
                List.of(profile("build", "build", 50)));
        assertEquals(50, shared.getMaxAgents());
        assertEquals(50, shared.getProfiles().getFirst().getMaxAgents());
        var legacy = "<io.jenkins.plugins.instabox.InstaboxCloud><name>fixture-legacy</name>"
                + "<endpoint>https://provider.invalid</endpoint><credentialsId>fixture-credential</credentialsId>"
                + "<label>fixture-linux</label><template>ci</template><remoteFs>/data/fixture-agent</remoteFs>"
                + "<initializationCommand>java -version</initializationCommand><maxAgents>LIMIT</maxAgents>"
                + "<vcpus>2</vcpus><memoryMiB>4096</memoryMiB><diskGiB>20</diskGiB>"
                + "<maxRunMinutes>15</maxRunMinutes></io.jenkins.plugins.instabox.InstaboxCloud>";
        assertEquals(50, ((InstaboxCloud) Jenkins.XSTREAM2.fromXML(legacy.replace("LIMIT", "50"))).getMaxAgents());
        assertThrows(RuntimeException.class, () -> Jenkins.XSTREAM2.fromXML(legacy.replace("LIMIT", "51")));

        InstaboxCloud cloud = cloud(50);
        var planned = List.copyOf(cloud.provision(Label.get("fixture-linux"), 51));
        assertEquals(50, planned.size());
        assertTrue(cloud.provision(Label.get("fixture-linux"), 1).isEmpty());
        var retiring = (InstaboxAgent) planned.getFirst().future.get();
        retiring.setRetentionStrategy(RetentionStrategy.NOOP);
        retiring.setLauncher(new hudson.slaves.JNLPLauncher());
        jenkins.jenkins.addNode(retiring);
        retiring.requestRetirement();
        // A retiring node keeps its slot until cleanup removes it.
        assertTrue(cloud.provision(Label.get("fixture-linux"), 1).isEmpty());
        retiring.terminate();
        assertNull(jenkins.jenkins.getNode(retiring.getNodeName()));
        assertEquals(1, cloud.provision(Label.get("fixture-linux"), 2).size());
    }

    @Test
    public void creationOperationSurvivesReloadBeforeAgentPreparation() throws Exception {
        var node = new InstaboxAgent("instabox-fixture-restart", cloud(1));
        node.setRetentionStrategy(RetentionStrategy.NOOP);
        node.setLauncher(new hudson.slaves.JNLPLauncher());
        jenkins.jenkins.addNode(node);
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
        var node = new InstaboxAgent("instabox-fixture-uncertain", cloud(1));
        node.setRetentionStrategy(RetentionStrategy.NOOP);
        node.setLauncher(new hudson.slaves.JNLPLauncher());
        jenkins.jenkins.addNode(node);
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
        var node = new InstaboxAgent("instabox-fixture-cleanup", cloud(1));
        node.setRetentionStrategy(RetentionStrategy.NOOP);
        node.setLauncher(new hudson.slaves.JNLPLauncher());
        jenkins.jenkins.addNode(node);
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

    @Test
    public void rejectedReplayPreservesUncertainOwnershipAcrossRestart() throws Exception {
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
        InstaboxCloud original = new InstaboxCloud(
                "fixture-cloud",
                "https://provider.invalid",
                "fixture-credential",
                "fixture-linux",
                "ci@fixture-v1",
                "/data/fixture-agent",
                "java -version",
                2,
                4,
                8192,
                20,
                15);
        original.setResizeDiskGiB(100);
        assertThrows(IllegalArgumentException.class, () -> original.setResizeDiskGiB(20));
        jenkins.jenkins.clouds.add(original);
        submitCloudForm(original);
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
    public void invalidProviderConfigurationIsRejectedBeforeProvisioning() {
        for (String endpoint : List.of(
                "http://provider.invalid",
                "https://user:password@provider.invalid",
                "https://provider.invalid/path",
                "https://provider.invalid/?token=secret",
                "https://provider.invalid/#fragment",
                "https://provider.invalid:0",
                "https://provider.invalid:65536")) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> new InstaboxCloud(
                            "fixture",
                            endpoint,
                            "fixture",
                            "fixture",
                            "ci",
                            "/data/fixture",
                            "true",
                            1,
                            2,
                            4096,
                            20,
                            15));
        }
        for (String template : List.of("", "ci template", "ci/other", "CI", "ci;id", "a".repeat(129))) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> new InstaboxCloud(
                            "fixture",
                            "https://provider.invalid",
                            "fixture",
                            "fixture",
                            template,
                            "/data/fixture",
                            "true",
                            1,
                            2,
                            4096,
                            20,
                            15));
        }
    }

    @Test
    public void configuredRequestSurvivesRestartAndReplaysTheSameSnapshotAndSize() throws Exception {
        var cloud = new InstaboxCloud(
                "fixture-configured",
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
        var configuration = machineConfiguration(200);
        String source = "a".repeat(40);
        String workflow = """
                {"repository":"example/site","branch":"devin/issue-45","pullRequest":123,"sourceSha":"%s"}
                """.formatted(source);
        String name = cloud.provisionConfiguredAgent("fixture-admission", configuration, workflow, source);
        var node = (InstaboxAgent) jenkins.jenkins.getNode(name);
        node.setRetentionStrategy(RetentionStrategy.NOOP);
        node.setLauncher(new hudson.slaves.JNLPLauncher());
        assertEquals("", node.getLabelString());
        assertTrue(node.getAssignedLabels().contains(Label.get(name)));
        assertFalse(Label.get("fixture-linux").matches(node.getAssignedLabels()));
        assertEquals(name, cloud.provisionConfiguredAgent("fixture-admission", configuration));
        assertThrows(
                IllegalArgumentException.class,
                () -> cloud.provisionConfiguredAgent("fixture-admission", machineConfiguration(100)));
        assertThrows(
                InstaboxCloud.CapacityUnavailableException.class,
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
        assertEquals(InstaboxCloud.configuredNodeName(cloud.name, "fixture-admission"), name);
        assertTrue(body.getString("name").matches("instabox-site-devin-issue-45-pr123-issue45-[a-f0-9]{16}"));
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
        assertThrows(
                IOException.class, () -> restoredCloud.provisionConfiguredAgent("fixture-admission", configuration));
    }

    @Test
    public void retirementPersistsWhileCreationIsWaitingForTheProvider() throws Exception {
        var node = new InstaboxAgent("instabox-fixture-cancel-create", cloud(1));
        node.setRetentionStrategy(RetentionStrategy.NOOP);
        node.setLauncher(new hudson.slaves.JNLPLauncher());
        jenkins.jenkins.addNode(node);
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
        assertEquals(
                List.of("POST", "GET"),
                transport.requests.stream()
                        .map(java.net.http.HttpRequest::method)
                        .toList());
    }

    @Test
    public void configuredRequestRejectsInvalidAndUnauthorizedInputBeforeAllocatingANode() throws Exception {
        var cloud = cloud(1);
        cloud.setResizeDiskGiB(200);
        var valid = new java.util.HashMap<String, Object>(machineConfiguration(200));
        valid.put("vcpus", 2);
        valid.put("memoryMiB", 4096);
        for (String field : valid.keySet()) {
            var missing = new java.util.HashMap<String, Object>(valid);
            missing.remove(field);
            assertThrows(
                    IllegalArgumentException.class, () -> cloud.provisionConfiguredAgent("fixture-input", missing));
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
            assertThrows(
                    IllegalArgumentException.class, () -> cloud.provisionConfiguredAgent("fixture-input", invalid));
        }
        assertThrows(IllegalArgumentException.class, () -> cloud.provisionConfiguredAgent("", valid));
        assertTrue(jenkins.jenkins.getNodes().isEmpty());
        jenkins.jenkins.setSecurityRealm(jenkins.createDummySecurityRealm());
        jenkins.jenkins.setAuthorizationStrategy(new org.jvnet.hudson.test.MockAuthorizationStrategy()
                .grant(Jenkins.READ)
                .everywhere()
                .to("fixture-reader"));
        try (var ignored = hudson.security.ACL.as2(
                hudson.model.User.getById("fixture-reader", true).impersonate2())) {
            assertThrows(
                    org.springframework.security.access.AccessDeniedException.class,
                    () -> cloud.provisionConfiguredAgent("fixture-input", valid));
            assertThrows(
                    org.springframework.security.access.AccessDeniedException.class,
                    () -> new InstaboxBuildConfiguration(
                            cloud.name, "fixture/check", 1, "SOURCE_SHA", "a".repeat(40), valid));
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

    private InstaboxProfile profile(String name, String labels, int cap) {
        return new InstaboxProfile(
                name,
                labels,
                "ci@2026-01-01.1",
                2,
                4096,
                "/work/fixture-agent",
                "/work/fixture-tmp",
                "/opt/jdk/bin/java",
                "java -version",
                cap,
                15,
                10,
                300);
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
            assertThrows(
                    IllegalArgumentException.class,
                    () -> cloud.provisionConfiguredAgent("fixture-request", machineConfiguration(20)));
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
        var pending = List.copyOf(cloud.provision(Label.get("build"), 1));
        assertEquals(1, pending.size());
        assertThrows(
                InstaboxCloud.CapacityUnavailableException.class,
                () -> cloud.provisionConfiguredAgent("fixture-request", configuration));
        // Persisting the pending allocation must not free a profile slot.
        var node = (InstaboxAgent) pending.getFirst().future.get();
        node.setRetentionStrategy(RetentionStrategy.NOOP);
        node.setLauncher(new hudson.slaves.JNLPLauncher());
        jenkins.jenkins.addNode(node);
        assertThrows(
                InstaboxCloud.CapacityUnavailableException.class,
                () -> cloud.provisionConfiguredAgent("fixture-request", configuration));
        cloud.recordConfigurationFailure(node, "initialization command");
        node.terminate();
        assertThrows(IOException.class, () -> cloud.provisionConfiguredAgent("fixture-request", configuration));
        assertTrue(jenkins.jenkins.getNodes().isEmpty());
        assertTrue(cloud.provision(Label.get("build"), 1).isEmpty());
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
        assertFalse(cloud.canProvision(Label.get("android-build && homelab")));
        assertFalse(cloud.canProvision(Label.get("ios-build && cloud")));
        var builds = List.copyOf(cloud.provision(Label.get("android-build && (cloud || homelab)"), 3));
        assertEquals(1, builds.size());
        var build = (InstaboxAgent) builds.getFirst().future.get();
        assertTrue(Label.get("android-build && cloud && !homelab").matches(build.getAssignedLabels()));
        assertEquals("build", build.getProfileName());
        // The first matching profile is full. A broad expression must not spill into the device profile.
        assertTrue(cloud.provision(Label.get("cloud"), 1).isEmpty());
        assertEquals(1, cloud.provision(Label.get("android-device && cloud"), 3).size());
        assertTrue(cloud.provision(Label.get("android-device && cloud"), 1).isEmpty());
        assertEquals("/work/fixture-agent", build.getRemoteFS());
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
        var build = (InstaboxAgent) restored.provision(Label.get("cloud && android-build"), 1)
                .iterator()
                .next()
                .future
                .get();
        assertEquals(100, build.getResizeDiskGiB());
        assertEquals(0, restored.getProfiles().get(1).getResizeDiskGiB());
        assertThrows(IllegalStateException.class, restored::getResizeDiskGiB);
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
        node.setRetentionStrategy(RetentionStrategy.NOOP);
        node.setLauncher(new hudson.slaves.JNLPLauncher());
        jenkins.jenkins.addNode(node);
        var transport = new InstaboxClientTest.RecordingClient();
        transport.reply(403, "private provider response");
        assertThrows(
                InstaboxClient.ApiException.class,
                () -> node.ensureMachine(
                        new InstaboxClient("https://provider.invalid", "fixture-credential", transport)));
        node.terminate();
        assertTrue(cloud.provision(Label.get("android-build"), 1).isEmpty());
        assertEquals(1, cloud.provision(Label.get("android-device"), 1).size());
        assertTrue(cloud.getProvisioningProblem().contains("HTTP 403"));
        assertFalse(cloud.getProvisioningProblem().contains("private provider response"));
    }

    @Test
    public void rejectionAfterUncertainCreationRetainsOwnership() throws Exception {
        var node = new InstaboxAgent("instabox-fixture-uncertain-auth", cloud(1));
        node.setRetentionStrategy(RetentionStrategy.NOOP);
        node.setLauncher(new hudson.slaves.JNLPLauncher());
        jenkins.jenkins.addNode(node);
        var transport = new InstaboxClientTest.RecordingClient();
        var api = new InstaboxClient("https://provider.invalid", "fixture-credential", transport);
        transport.reply(503, "unknown outcome");
        assertThrows(IOException.class, () -> node.ensureMachine(api));
        transport.reply(401, "key revoked after original request");
        assertThrows(IOException.class, () -> node.ensureMachine(api));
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
        node.setRetentionStrategy(RetentionStrategy.NOOP);
        node.setLauncher(new hudson.slaves.JNLPLauncher());
        jenkins.jenkins.addNode(node);
        cloud.recordConfigurationFailure(node, "initialization command");
        assertTrue(cloud.provision(Label.get("android-build"), 1).isEmpty());
        // A concurrent launch succeeding or reporting a transient error must not lift the block.
        cloud.clearFailure("build");
        cloud.recordLaunchFailure("build", "SSH connection");
        assertTrue(cloud.provision(Label.get("android-build"), 1).isEmpty());
        assertTrue(cloud.getProvisioningProblem().contains("automatic provisioning stopped"));
        assertEquals(1, cloud.provision(Label.get("android-device"), 1).size());
        var replacement = submitCloudForm(cloud);
        assertEquals("", replacement.getProvisioningProblem());
        assertEquals(1, replacement.provision(Label.get("android-build"), 1).size());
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
        assertEquals(1, corrected.provision(Label.get("android-build"), 1).size());
    }

    @Test
    public void invalidProfilesCannotReachProvisioning() {
        for (String path : List.of("/", "/tmp", "/work/../agent", "/work/./agent", "/work/agent'", "/work/agent;id")) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> new InstaboxProfile(
                            "fixture",
                            "cloud build",
                            "ci",
                            2,
                            4096,
                            path,
                            "/work/tmp",
                            "java",
                            "java -version",
                            0,
                            15,
                            10,
                            300));
        }
        for (String labels : List.of("", "cloud && build", "cloud cloud")) {
            assertThrows(IllegalArgumentException.class, () -> profile("fixture", labels, 0));
        }
        assertThrows(
                IllegalArgumentException.class,
                () -> new InstaboxProfile(
                        "fixture",
                        "cloud build",
                        "ci",
                        2,
                        0,
                        "/work/agent",
                        "/work/tmp",
                        "java",
                        "java -version",
                        0,
                        15,
                        10,
                        300));
        assertThrows(
                IllegalArgumentException.class,
                () -> new InstaboxCloud(
                        "fixture",
                        "https://provider.invalid/path",
                        "fixture-credential",
                        1,
                        List.of(profile("build", "cloud build", 0))));
        assertThrows(
                IllegalArgumentException.class,
                () -> new InstaboxCloud("fixture", "https://provider.invalid", "fixture-credential", 1, List.of()));
        assertThrows(
                IllegalArgumentException.class,
                () -> new InstaboxCloud(
                        "fixture",
                        "https://provider.invalid",
                        "fixture-credential",
                        1,
                        List.of(profile("build", "cloud build", 0), profile("other", "cloud build", 0))));
    }

    @Test
    public void legacyCloudXmlMigratesWithoutChangingItsLabelOrCapacity() throws Exception {
        var xml = "<io.jenkins.plugins.instabox.InstaboxCloud><name>fixture-legacy</name>"
                + "<endpoint>https://provider.invalid</endpoint><credentialsId>fixture-credential</credentialsId>"
                + "<label>fixture-linux</label><template>ci</template><remoteFs>/data/fixture-agent</remoteFs>"
                + "<initializationCommand>java -version</initializationCommand><maxAgents>2</maxAgents>"
                + "<vcpus>2</vcpus><memoryMiB>4096</memoryMiB><diskGiB>20</diskGiB>"
                + "<maxRunMinutes>15</maxRunMinutes><resizeDiskGiB>100</resizeDiskGiB>"
                + "</io.jenkins.plugins.instabox.InstaboxCloud>";
        var restored = (InstaboxCloud) Jenkins.XSTREAM2.fromXML(xml);
        assertEquals("fixture-linux", restored.getProfiles().getFirst().getLabels());
        assertEquals("fixture-credential", restored.getCredentialsId());
        assertEquals(2, restored.provision(Label.get("fixture-linux"), 3).size());
        var readback = (InstaboxCloud) Jenkins.XSTREAM2.fromXML(Jenkins.XSTREAM2.toXML(restored));
        assertEquals("fixture-linux", readback.getLabel());
        assertEquals("ci", readback.getTemplate());
        assertEquals("/data/fixture-agent", readback.getRemoteFs());
        assertEquals("java -version", readback.getInitializationCommand());
        assertEquals(2, readback.getVcpus());
        assertEquals(4096, readback.getMemoryMiB());
        assertEquals(20, readback.getDiskGiB());
        assertEquals(15, readback.getMaxRunMinutes());
        assertEquals(100, readback.getResizeDiskGiB());
        var replacement = new InstaboxCloud(
                readback.name,
                readback.getEndpoint(),
                readback.getCredentialsId(),
                readback.getLabel(),
                readback.getTemplate(),
                readback.getRemoteFs(),
                readback.getInitializationCommand(),
                readback.getMaxAgents(),
                readback.getVcpus(),
                readback.getMemoryMiB(),
                readback.getDiskGiB(),
                readback.getMaxRunMinutes());
        replacement.setResizeDiskGiB(readback.getResizeDiskGiB());
        assertEquals("fixture-linux", replacement.getProfiles().getFirst().getLabels());
        jenkins.jenkins.clouds.add(replacement);
        var submitted = submitCloudForm(replacement);
        assertEquals(20, submitted.getDiskGiB());
        assertEquals("fixture-linux", submitted.getLabel());
        assertEquals(100, submitted.getResizeDiskGiB());
        var canonical =
                (InstaboxCloud) Jenkins.XSTREAM2.fromXML(xml.replace("/data/fixture-agent", "/data//fixture-agent/"));
        assertEquals("/data/fixture-agent", canonical.getRemoteFs());
        assertEquals(
                "/data/fixture-agent/tmp", canonical.getProfiles().getFirst().getTempDirectory());
        assertThrows(
                IllegalArgumentException.class,
                () -> new InstaboxCloud(
                        readback.name,
                        readback.getEndpoint(),
                        readback.getCredentialsId(),
                        readback.getLabel(),
                        readback.getTemplate(),
                        readback.getRemoteFs(),
                        readback.getInitializationCommand(),
                        readback.getMaxAgents(),
                        readback.getVcpus(),
                        readback.getMemoryMiB(),
                        40,
                        readback.getMaxRunMinutes()));
    }

    @Test
    public void flatOperatorAccessCannotDiscardProfileSettings() {
        var multiple = new InstaboxCloud(
                "fixture-flat",
                "https://provider.invalid",
                "fixture-credential",
                2,
                List.of(profile("build", "cloud build", 0), profile("device", "cloud device", 0)));
        assertThrows(IllegalStateException.class, multiple::getLabel);
        var customized = new InstaboxCloud(
                "fixture-custom",
                "https://provider.invalid",
                "fixture-credential",
                2,
                List.of(profile("legacy", "cloud build", 0)));
        assertThrows(IllegalStateException.class, customized::getRemoteFs);
    }

    @Test
    public void legacyUncertainNodeReplaysTheOriginalBodyAfterUpgrade() throws Exception {
        var node = new InstaboxAgent("instabox-fixture-upgrade", cloud(1));
        node.setRetentionStrategy(RetentionStrategy.NOOP);
        node.setLauncher(new hudson.slaves.JNLPLauncher());
        jenkins.jenkins.addNode(node);
        var transport = new InstaboxClientTest.RecordingClient();
        var api = new InstaboxClient("https://provider.invalid", "fixture-credential", transport);
        transport.reply(503, "unknown outcome");
        assertThrows(IOException.class, () -> node.ensureMachine(api));
        String xml = Jenkins.XSTREAM2.toXML(node).replace("<diskGiB>0</diskGiB>", "<diskGiB>20</diskGiB>");
        xml = xml.replace("<remoteFS>/data/fixture-agent</remoteFS>", "<remoteFS>/data//fixture-agent/</remoteFS>");
        for (String field : List.of(
                "profileName",
                "tempDirectory",
                "javaExecutable",
                "provisioningTimeoutMinutes",
                "bootstrapTimeoutSeconds",
                "createRequest",
                "connectedAt")) {
            xml = xml.replaceAll("(?s)<" + field + ">.*?</" + field + ">", "");
        }
        var restored = (InstaboxAgent) Jenkins.XSTREAM2.fromXML(xml);
        String id = "m_00000000000000000000000000";
        transport.reply(
                202, "{\"machineId\":\"" + id + "\",\"id\":\"op_00000000000000000000000000\",\"type\":\"create\"}");
        transport.reply(200, creationOperation(id, "succeeded"));
        restored.ensureMachine(api);
        assertEquals("legacy", restored.getProfileName());
        assertTrue(InstaboxLauncher.prepareCommand(restored)
                .startsWith("mkdir -p '/data/fixture-agent' '/data/fixture-agent/tmp'"));
        var body = net.sf.json.JSONObject.fromObject(InstaboxClientTest.readBody(transport.requests.get(1)));
        assertEquals(20, body.getInt("persistentDiskGiB"));
        assertEquals(300, body.getInt("autoSuspendAfterSeconds"));
        assertEquals(15, body.getInt("maxRunMinutes"));
        assertEquals(1800, body.getInt("deleteAfterSeconds"));
        assertEquals(
                node.getNodeName(),
                transport
                        .requests
                        .get(1)
                        .headers()
                        .firstValue("Idempotency-Key")
                        .orElseThrow());
    }

    private static String creationOperation(String machineId, String state) {
        return "{\"id\":\"op_00000000000000000000000000\",\"machineId\":\"" + machineId
                + "\",\"type\":\"create\",\"state\":\"" + state + "\"}";
    }

    private static String machine(String id, String name) {
        return "{\"id\":\"" + id + "\",\"name\":\"" + name + "\",\"state\":\"running\",\"runtime\":{\"ready\":true}}";
    }
}
