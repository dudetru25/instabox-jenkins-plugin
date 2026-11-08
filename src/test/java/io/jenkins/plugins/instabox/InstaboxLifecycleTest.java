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

    private InstaboxCloud submitCloudForm(InstaboxCloud cloud) throws Exception {
        try (var browser = jenkins.createWebClient()) {
            jenkins.submit(browser.goTo(cloud.getUrl() + "configure").getFormByName("config"));
        }
        return (InstaboxCloud) jenkins.jenkins.getCloud(cloud.name);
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
        IOException failure = assertThrows(IOException.class, () -> node.ensureMachine(api));
        assertTrue(node.deferLaunchFailure(failure));
        assertFalse(node.isRetiring());
        jenkins.jenkins.reload();
        var restored = (InstaboxAgent) jenkins.jenkins.getNode(node.getNodeName());
        String id = "m_00000000000000000000000000";
        transport.reply(202, "{\"machineId\":\"" + id + "\",\"id\":\"op_00000000000000000000000000\",\"type\":\"create\"}");
        transport.reply(200, creationOperation(id, "succeeded"));
        assertEquals(id, restored.ensureMachine(api).id());
        assertEquals(List.of("POST", "POST", "GET"), transport.requests.stream().map(request -> request.method()).toList());
        assertEquals(transport.requests.get(0).headers().firstValue("Idempotency-Key"),
                transport.requests.get(1).headers().firstValue("Idempotency-Key"));
        assertEquals(InstaboxClientTest.readBody(transport.requests.get(0)),
                InstaboxClientTest.readBody(transport.requests.get(1)));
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

    @Test public void configurationRoundTripPreservesCapacityAndCredentialReference() throws Exception {
        InstaboxCloud original = cloud(2);
        original.setResizeDiskGiB(100);
        assertThrows(IllegalArgumentException.class, () -> original.setResizeDiskGiB(20));
        jenkins.jenkins.clouds.add(original);
        jenkins.jenkins.save();
        jenkins.jenkins.reload();
        var restored = (InstaboxCloud) jenkins.jenkins.getCloud("fixture-cloud");
        assertEquals(2, restored.provision(Label.get("fixture-linux"), 3).size());
        assertEquals("fixture-credential", restored.getCredentialsId());
        assertEquals(100, new InstaboxAgent("instabox-fixture-resize", restored).getResizeDiskGiB());
        assertThrows(IllegalArgumentException.class, () -> new InstaboxCloud("fixture", "http://provider.invalid",
                "fixture", "fixture", "universal", "/data/fixture", "true", 1, 2, 4096, 20, 15));
    }

    private InstaboxProfile profile(String name, String labels, int cap) {
        return new InstaboxProfile(name, labels, "ci@2026-01-01.1", 2, 4096,
                "/work/fixture-agent", "/work/fixture-tmp", "/opt/jdk/bin/java", "java -version", cap, 15, 10, 300);
    }

    @Test public void profileLabelsRespectProviderEligibilityAndSharedCapacity() throws Exception {
        var cloud = new InstaboxCloud("fixture-profiles", "https://provider.invalid", "fixture-credential", 2,
                List.of(profile("build", "cloud instabox linux android-build small", 1),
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

    @Test public void persistedProfilesAndLaunchSettingsSurviveFormSubmission() throws Exception {
        var original = new InstaboxCloud("fixture-form", "https://provider.invalid", "fixture-credential", 2,
                List.of(profile("build", "cloud android-build", 1), profile("device", "cloud android-device", 0)));
        original.getProfiles().getFirst().setResizeDiskGiB(100);
        for (int invalid : new int[] {-1, 20, 1025}) {
            assertThrows(IllegalArgumentException.class, () -> original.getProfiles().getFirst().setResizeDiskGiB(invalid));
        }
        jenkins.jenkins.clouds.add(original);
        var submitted = submitCloudForm(original);
        jenkins.jenkins.save();
        jenkins.jenkins.reload();
        var restored = (InstaboxCloud) jenkins.jenkins.getCloud(submitted.name);
        assertEquals(2, restored.getProfiles().size());
        var build = (InstaboxAgent) restored.provision(Label.get("cloud && android-build"), 1).iterator().next().future.get();
        assertEquals(100, build.getResizeDiskGiB());
        assertEquals(0, restored.getProfiles().get(1).getResizeDiskGiB());
        assertThrows(IllegalStateException.class, restored::getResizeDiskGiB);
        assertEquals("mkdir -p '/work/fixture-agent' '/work/fixture-tmp' && chmod 700 '/work/fixture-agent' '/work/fixture-tmp'",
                InstaboxLauncher.prepareCommand(build));
        assertEquals("cd '/work/fixture-agent' && export TMPDIR='/work/fixture-tmp' && exec '/opt/jdk/bin/java'"
                + " -Djava.io.tmpdir='/work/fixture-tmp' -jar agent.jar -workDir '/work/fixture-agent'",
                InstaboxLauncher.launchCommand(build));
    }

    @Test public void rejectedProfileBacksOffWithoutBlockingOtherProfiles() throws Exception {
        var cloud = new InstaboxCloud("fixture-backoff", "https://provider.invalid", "fixture-credential", 2,
                List.of(profile("build", "cloud android-build", 0), profile("device", "cloud android-device", 0)));
        jenkins.jenkins.clouds.add(cloud);
        var node = new InstaboxAgent("instabox-fixture-rejected", cloud, cloud.getProfiles().getFirst());
        node.setRetentionStrategy(RetentionStrategy.NOOP);
        node.setLauncher(new hudson.slaves.JNLPLauncher());
        jenkins.jenkins.addNode(node);
        var transport = new InstaboxClientTest.RecordingClient();
        transport.reply(403, "private provider response");
        assertThrows(InstaboxClient.ApiException.class,
                () -> node.ensureMachine(new InstaboxClient("https://provider.invalid", "fixture-credential", transport)));
        node.terminate();
        assertTrue(cloud.provision(Label.get("android-build"), 1).isEmpty());
        assertEquals(1, cloud.provision(Label.get("android-device"), 1).size());
        assertTrue(cloud.getProvisioningProblem().contains("HTTP 403"));
        assertFalse(cloud.getProvisioningProblem().contains("private provider response"));
    }

    @Test public void rejectionAfterUncertainCreationRetainsOwnership() throws Exception {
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

    @Test public void failedPreparationStopsReprovisioningUntilConfigurationIsSaved() throws Exception {
        var cloud = new InstaboxCloud("fixture-preparation", "https://provider.invalid", "fixture-credential", 2,
                List.of(profile("build", "cloud android-build", 0), profile("device", "cloud android-device", 0)));
        jenkins.jenkins.clouds.add(cloud);
        var node = new InstaboxAgent("instabox-fixture-preparation", cloud, cloud.getProfiles().getFirst());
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
        var correctedProfile = new InstaboxProfile("build", "cloud android-build", "ci@2026-01-01.1", 2, 4096,
                "/work/fixture-agent", "/work/fixture-tmp", "/opt/jdk/bin/java", "java -version && true", 0, 15, 10, 300);
        var corrected = new InstaboxCloud(cloud.name, cloud.getEndpoint(), cloud.getCredentialsId(), 2,
                List.of(correctedProfile));
        corrected.recordConfigurationFailure(node, "initialization command");
        assertEquals("", corrected.getProvisioningProblem());
        assertEquals(1, corrected.provision(Label.get("android-build"), 1).size());
    }

    @Test public void invalidProfilesCannotReachProvisioning() {
        for (String path : List.of("/", "/tmp", "/work/../agent", "/work/./agent", "/work/agent'", "/work/agent;id")) {
            assertThrows(IllegalArgumentException.class, () -> new InstaboxProfile("fixture", "cloud build",
                    "ci", 2, 4096, path, "/work/tmp", "java", "java -version", 0, 15, 10, 300));
        }
        for (String labels : List.of("", "cloud && build", "cloud cloud")) {
            assertThrows(IllegalArgumentException.class, () -> profile("fixture", labels, 0));
        }
        assertThrows(IllegalArgumentException.class, () -> new InstaboxProfile("fixture", "cloud build", "ci",
                2, 0, "/work/agent", "/work/tmp", "java", "java -version", 0, 15, 10, 300));
        assertThrows(IllegalArgumentException.class, () -> new InstaboxCloud("fixture", "https://provider.invalid/path",
                "fixture-credential", 1, List.of(profile("build", "cloud build", 0))));
        assertThrows(IllegalArgumentException.class, () -> new InstaboxCloud("fixture", "https://provider.invalid",
                "fixture-credential", 1, List.of()));
        assertThrows(IllegalArgumentException.class, () -> new InstaboxCloud("fixture", "https://provider.invalid",
                "fixture-credential", 1, List.of(profile("build", "cloud build", 0), profile("other", "cloud build", 0))));
    }

    @Test public void legacyCloudXmlMigratesWithoutChangingItsLabelOrCapacity() throws Exception {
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
        var replacement = new InstaboxCloud(readback.name, readback.getEndpoint(), readback.getCredentialsId(),
                readback.getLabel(), readback.getTemplate(), readback.getRemoteFs(), readback.getInitializationCommand(),
                readback.getMaxAgents(), readback.getVcpus(), readback.getMemoryMiB(), readback.getDiskGiB(),
                readback.getMaxRunMinutes());
        replacement.setResizeDiskGiB(readback.getResizeDiskGiB());
        assertEquals("fixture-linux", replacement.getProfiles().getFirst().getLabels());
        jenkins.jenkins.clouds.add(replacement);
        var submitted = submitCloudForm(replacement);
        assertEquals(20, submitted.getDiskGiB());
        assertEquals("fixture-linux", submitted.getLabel());
        assertEquals(100, submitted.getResizeDiskGiB());
        var canonical = (InstaboxCloud) Jenkins.XSTREAM2.fromXML(xml.replace("/data/fixture-agent", "/data//fixture-agent/"));
        assertEquals("/data/fixture-agent", canonical.getRemoteFs());
        assertEquals("/data/fixture-agent/tmp", canonical.getProfiles().getFirst().getTempDirectory());
        assertThrows(IllegalArgumentException.class, () -> new InstaboxCloud(readback.name, readback.getEndpoint(),
                readback.getCredentialsId(), readback.getLabel(), readback.getTemplate(), readback.getRemoteFs(),
                readback.getInitializationCommand(), readback.getMaxAgents(), readback.getVcpus(),
                readback.getMemoryMiB(), 40, readback.getMaxRunMinutes()));
    }

    @Test public void flatOperatorAccessCannotDiscardProfileSettings() {
        var multiple = new InstaboxCloud("fixture-flat", "https://provider.invalid", "fixture-credential", 2,
                List.of(profile("build", "cloud build", 0), profile("device", "cloud device", 0)));
        assertThrows(IllegalStateException.class, multiple::getLabel);
        var customized = new InstaboxCloud("fixture-custom", "https://provider.invalid", "fixture-credential", 2,
                List.of(profile("legacy", "cloud build", 0)));
        assertThrows(IllegalStateException.class, customized::getRemoteFs);
    }

    @Test public void legacyUncertainNodeReplaysTheOriginalBodyAfterUpgrade() throws Exception {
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
        for (String field : List.of("profileName", "tempDirectory", "javaExecutable", "provisioningTimeoutMinutes",
                "bootstrapTimeoutSeconds", "createRequest", "connectedAt")) {
            xml = xml.replaceAll("(?s)<" + field + ">.*?</" + field + ">", "");
        }
        var restored = (InstaboxAgent) Jenkins.XSTREAM2.fromXML(xml);
        String id = "m_00000000000000000000000000";
        transport.reply(202, "{\"machineId\":\"" + id + "\",\"id\":\"op_00000000000000000000000000\",\"type\":\"create\"}");
        transport.reply(200, creationOperation(id, "succeeded"));
        restored.ensureMachine(api);
        assertEquals("legacy", restored.getProfileName());
        assertTrue(InstaboxLauncher.prepareCommand(restored).startsWith("mkdir -p '/data/fixture-agent' '/data/fixture-agent/tmp'"));
        var body = net.sf.json.JSONObject.fromObject(InstaboxClientTest.readBody(transport.requests.get(1)));
        assertEquals(20, body.getInt("persistentDiskGiB"));
        assertEquals(300, body.getInt("autoSuspendAfterSeconds"));
        assertEquals(15, body.getInt("maxRunMinutes"));
        assertEquals(1800, body.getInt("deleteAfterSeconds"));
        assertEquals(node.getNodeName(), transport.requests.get(1).headers().firstValue("Idempotency-Key").orElseThrow());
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
