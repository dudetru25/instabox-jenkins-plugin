package io.jenkins.plugins.instabox;

import java.util.Locale;
import java.util.regex.Pattern;
import net.sf.json.JSONException;
import net.sf.json.JSONObject;

final class InstaboxMachineName {
    static final String PREFIX = "instabox-";
    private static final int MAX_LENGTH = 63;
    private static final Pattern ISSUE = Pattern.compile("(?:^|/)issue-([1-9][0-9]{0,9})(?:[-/]|$)");

    private InstaboxMachineName() {}

    static boolean isValid(String name) {
        return name != null && name.length() <= MAX_LENGTH && name.matches("[a-z0-9][a-z0-9-]*");
    }

    static String forBuild(String nodeName, String admittedWorkflow, String sourceSha) {
        if (admittedWorkflow == null || sourceSha == null) return nodeName;
        JSONObject workflow;
        try {
            workflow = JSONObject.fromObject(admittedWorkflow);
        } catch (JSONException invalidMetadata) {
            return nodeName;
        }
        if (!sourceSha.equals(workflow.opt("sourceSha"))
                || !(workflow.opt("repository") instanceof String repository)
                || !repository.matches("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+")
                || !(workflow.opt("branch") instanceof String sourceBranch)) {
            return nodeName;
        }
        String branch = workflow.opt("pullRequestHeadBranch") instanceof String headBranch ? headBranch : sourceBranch;
        String repoSlug = slug(repository.substring(repository.indexOf('/') + 1));
        String branchSlug = slug(branch);
        if (repoSlug.isEmpty()) return nodeName;
        // A valid Unicode PR ref can have no characters usable in a provider name.
        if (branchSlug.isEmpty()) {
            if (!workflow.has("pullRequestHeadBranch")) return nodeName;
            branchSlug = "branch";
        }

        String suffix =
                "-" + nodeName.substring(PREFIX.length()).replace("-", "").substring(0, 16);
        var issue = ISSUE.matcher(branch.toLowerCase(Locale.ROOT));
        if (issue.find()) suffix = "-issue" + issue.group(1) + suffix;
        Object pullRequest = workflow.opt("pullRequest");
        if (pullRequest instanceof Integer number && number > 0) suffix = "-pr" + number + suffix;

        // Trim display text first. Keep the PR, issue and stable allocation suffix intact.
        int displayLength = MAX_LENGTH - PREFIX.length() - suffix.length();
        repoSlug = shorten(repoSlug, Math.min(displayLength - 2, 24));
        branchSlug = shorten(branchSlug, displayLength - repoSlug.length() - 1);
        return PREFIX + repoSlug + "-" + branchSlug + suffix;
    }

    private static String slug(String value) {
        return value.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("^-|-$", "");
    }

    private static String shorten(String value, int maxLength) {
        return value.substring(0, Math.min(value.length(), maxLength)).replaceFirst("-$", "");
    }
}
