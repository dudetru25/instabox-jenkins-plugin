package io.jenkins.plugins.instabox;

import static org.junit.Assert.*;

import hudson.model.Label;
import hudson.slaves.RetentionStrategy;
import java.io.IOException;
import java.util.List;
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

    @Test public void persistedIdentityPreventsSecondCreationAfterReload() throws Exception {
        var node = new InstaboxAgent("instabox-fixture-restart", cloud(1));
        node.setRetentionStrategy(RetentionStrategy.NOOP);
            node.setLauncher(new hudson.slaves.JNLPLauncher());
        jenkins.jenkins.addNode(node);
        var transport = new InstaboxClientTest.RecordingClient();
        String id = "m_00000000000000000000000000";
        transport.reply(202, "{\"machineId\":\"" + id + "\",\"type\":\"create\"}");
        var api = new InstaboxClient("https://provider.invalid", "fixture-credential", transport);
        assertEquals(id, node.ensureMachine(api).id());
        node.markUsed();
        jenkins.jenkins.reload();
        var restored = (InstaboxAgent) jenkins.jenkins.getNode(node.getNodeName());
        transport.reply(200, machine(id, node.getNodeName()));
        assertEquals(id, restored.ensureMachine(api).id());
        assertEquals(List.of("POST", "GET"), transport.requests.stream().map(request -> request.method()).toList());
        assertEquals(node.getNodeName(), transport.requests.getFirst().headers().firstValue("Idempotency-Key").orElseThrow());
    }

    @Test public void uncertainCreationReconcilesSameNameWithoutAnotherPost() throws Exception {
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
        transport.reply(200, "{\"machines\":[" + machine(id, node.getNodeName()) + "],\"nextCursor\":null}");
        assertEquals(id, restored.ensureMachine(api).id());
        assertEquals(List.of("POST", "GET"), transport.requests.stream().map(request -> request.method()).toList());
    }

    @Test public void failedCleanupKeepsPersistedOwnershipAndRejectsReuse() throws Exception {
        var node = new InstaboxAgent("instabox-fixture-cleanup", cloud(1));
        node.setRetentionStrategy(RetentionStrategy.NOOP);
            node.setLauncher(new hudson.slaves.JNLPLauncher());
        jenkins.jenkins.addNode(node);
        var transport = new InstaboxClientTest.RecordingClient();
        transport.reply(202, "{\"machineId\":\"m_00000000000000000000000000\",\"type\":\"create\"}");
        var api = new InstaboxClient("https://provider.invalid", "fixture-credential", transport);
        node.ensureMachine(api);
        assertThrows(IOException.class, node::terminate); // Missing credential is a real cleanup failure.
        assertSame(node, jenkins.jenkins.getNode(node.getNodeName()));
        assertTrue(node.isRetiring());
        assertThrows(IOException.class, () -> node.ensureMachine(api));
        assertEquals(1, transport.requests.size());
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
        jenkins.jenkins.clouds.add(original);
        jenkins.jenkins.save();
        jenkins.jenkins.reload();
        var restored = (InstaboxCloud) jenkins.jenkins.getCloud("fixture-cloud");
        assertEquals(2, restored.provision(Label.get("fixture-linux"), 3).size());
        assertEquals("fixture-credential", restored.getCredentialsId());
        assertThrows(IllegalArgumentException.class, () -> new InstaboxCloud("fixture", "http://provider.invalid",
                "fixture", "fixture", "universal", "/data/fixture", "true", 1, 2, 4096, 20, 15));
    }

    private static String machine(String id, String name) {
        return "{\"id\":\"" + id + "\",\"name\":\"" + name
                + "\",\"state\":\"running\",\"runtime\":{\"ready\":true}}";
    }
}
