package io.jenkins.plugins.instabox;

import static org.junit.Assert.*;

import hudson.ExtensionList;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import jenkins.model.Jenkins;
import org.junit.Rule;
import org.junit.Test;
import org.jvnet.hudson.test.JenkinsRule;

public class InstaboxUpdateMonitorTest {
    @Rule
    public JenkinsRule jenkins = new JenkinsRule();

    private static final String RELEASE = """
            {"tag_name":"v0.1.10","draft":false,"prerelease":false,"assets":[
              {"name":"instabox.hpi","state":"uploaded","size":123,"digest":"sha256:%s"},
              {"name":"instabox.hpi.sha256","state":"uploaded","size":79,"digest":"sha256:%s"}]}
            """.formatted("a".repeat(64), "b".repeat(64));

    @Test
    public void manageJenkinsShowsOnlyANewerCompleteRelease() throws Exception {
        var monitor = ExtensionList.lookupSingleton(InstaboxUpdateMonitor.class);
        var http = new InstaboxClientTest.RecordingClient();
        var manifest = jenkins.jenkins
                .getPluginManager()
                .getPlugin("instabox")
                .getManifest()
                .getMainAttributes();
        String original = manifest.getValue("Plugin-Version");
        String commit = " (" + "a".repeat(40) + ")";
        assertEquals(Jenkins.ADMINISTER, monitor.getRequiredPermission());
        assertFalse(monitor.isActivated());
        try (var browser = jenkins.createWebClient()) {
            manifest.putValue("Plugin-Version", "0.1.9" + commit);
            http.reply(200, RELEASE);
            monitor.check(http);
            var request = http.requests.getFirst();
            assertEquals("GET", request.method());
            assertEquals(
                    "https://api.github.com/repos/dudetru25/instabox-jenkins-plugin/releases/latest",
                    request.uri().toString());
            assertTrue(request.headers().firstValue("Authorization").isEmpty());
            assertTrue(request.headers().firstValue("X-API-Key").isEmpty());
            assertTrue(monitor.isActivated());
            var page = browser.goTo("manage/");
            assertEquals(
                    monitor.getRepository() + "/releases/tag/v0.1.10",
                    page.getAnchorByText("InstaBox 0.1.10").getHrefAttribute());
            assertTrue(page.asNormalizedText().contains("You have 0.1.9 installed."));
            assertEquals(1, http.requests.size());

            http.reply(503, "");
            assertThrows(IOException.class, () -> monitor.check(http));
            assertFalse(monitor.isActivated());
            for (String installed : List.of("0.1.10", "0.1.11")) {
                manifest.putValue("Plugin-Version", installed + commit);
                http.reply(200, RELEASE);
                monitor.check(http);
                assertFalse(monitor.isActivated());
            }
            assertFalse(browser.goTo("manage/").asNormalizedText().contains("InstaBox 0.1.10"));
            manifest.putValue("Plugin-Version", "0.1.0-SNAPSHOT (local)");
            http.reply(200, RELEASE.replace("v0.1.10", "v0.1.1"));
            monitor.check(http);
            assertEquals("0.1.1", monitor.getAvailableVersion());
            manifest.putValue("Plugin-Version", "???");
            http.reply(200, RELEASE);
            assertThrows(IOException.class, () -> monitor.check(http));
            assertFalse(monitor.isActivated());
        } finally {
            manifest.putValue("Plugin-Version", original);
        }
    }

    @Test
    public void rejectsUnpublishedOrIncompleteMetadata() {
        for (String invalid : List.of(
                "null",
                "invalid",
                RELEASE.replace("\"draft\":false", "\"draft\":true"),
                RELEASE.replace("\"prerelease\":false", "\"prerelease\":true"),
                RELEASE.replace("v0.1.10", "v0.1.10-rc1"),
                RELEASE.replace("instabox.hpi.sha256", "instabox.hpi"),
                RELEASE.replace("uploaded", "new"),
                RELEASE.replace("sha256:", "invalid:"),
                RELEASE.replace("123", "0"),
                RELEASE.substring(0, RELEASE.indexOf("[")) + "[]}")) {
            assertThrows(
                    IOException.class,
                    () -> InstaboxUpdateMonitor.releaseVersion(invalid.getBytes(StandardCharsets.UTF_8)));
        }
    }
}
