package io.jenkins.plugins.instabox;

import static org.junit.Assert.*;

import net.sf.json.JSONObject;
import org.junit.Test;

public class InstaboxMachineNameTest {
    private static final String NODE = "instabox-abcdef12-3456-7890-affe-123456789000";
    private static final String SOURCE = "a".repeat(40);

    @Test
    public void usesOnlyKnownBuildMetadataAndKeepsIdentityWhenTruncating() {
        var workflow = new JSONObject();
        workflow.put("repository", "example/Demo-Repo");
        workflow.put("branch", "issue-45");
        workflow.put("sourceSha", SOURCE);
        workflow.put("pullRequest", 123);

        assertEquals(
                "instabox-demo-repo-issue-45-pr123-issue45-abcdef1234567890",
                InstaboxMachineName.forBuild(NODE, workflow.toString(), SOURCE));
        workflow.put("branch", "devin/issue-45-" + "long/".repeat(40));
        String bounded = InstaboxMachineName.forBuild(NODE, workflow.toString(), SOURCE);
        assertTrue(bounded.matches("[a-z0-9-]{1,63}"));
        assertTrue(bounded.endsWith("-pr123-issue45-abcdef1234567890"));
        assertEquals(NODE, InstaboxMachineName.forBuild(NODE, workflow.toString(), "b".repeat(40)));
        assertEquals(NODE, InstaboxMachineName.forBuild(NODE, workflow.toString(), null));
        assertEquals(NODE, InstaboxMachineName.forBuild(NODE, "bad metadata", SOURCE));

        workflow.remove("pullRequest");
        workflow.put("branch", "main");
        assertEquals(
                "instabox-demo-repo-main-abcdef1234567890",
                InstaboxMachineName.forBuild(NODE, workflow.toString(), SOURCE));
        workflow.put("pullRequestHeadBranch", "修正");
        assertEquals(
                "instabox-demo-repo-branch-abcdef1234567890",
                InstaboxMachineName.forBuild(NODE, workflow.toString(), SOURCE));
    }
}
