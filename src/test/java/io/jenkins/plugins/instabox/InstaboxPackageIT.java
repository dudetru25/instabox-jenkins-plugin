package io.jenkins.plugins.instabox;

import static org.junit.Assert.*;

import hudson.model.Cause;
import hudson.model.CauseAction;
import hudson.model.ParametersAction;
import hudson.model.ParametersDefinitionProperty;
import hudson.model.Result;
import hudson.model.StringParameterDefinition;
import hudson.model.StringParameterValue;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.concurrent.TimeUnit;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.junit.Rule;
import org.junit.Test;
import org.jvnet.hudson.test.JenkinsRule;

/** Run explicitly after ci/check.sh so Jenkins can exercise the Maven-built HPI and its checksum. */
public class InstaboxPackageIT {
    @Rule
    public JenkinsRule jenkins = new JenkinsRule();

    private static ParametersAction parameters(String sha, int build) {
        return new ParametersAction(
                new StringParameterValue("SOURCE_SHA", sha),
                new StringParameterValue("VERIFY_BUILD", Integer.toString(build)));
    }

    private static String jobScript(Path source, String sha, String file) throws Exception {
        // Supply the trusted checkout and the finished Maven check locally. Run both Jenkins scripts unmodified.
        return """
                def scm = [:]
                def checkout(value) {
                    writeFile file: 'ci/hpi.py', text: '%s', encoding: 'Base64'
                    writeFile file: 'ci/prerelease.py', text: '''
import os
assert os.environ["PUBLISH"] == "true"
assert os.environ["GH_TOKEN"] == "synthetic-publisher"
print("Release gate reached")
'''
                    writeFile file: 'ci/check.sh', text: '''
                        set -eu
                        mkdir -p target/surefire-reports
                        cp "$FIXTURE"/target/instabox.hpi "$FIXTURE"/target/instabox.hpi.sha256 target/
                        cp "$FIXTURE"/target/surefire-reports/TEST-*InstaboxClientTest.xml target/surefire-reports/
                    '''
                    return [GIT_URL: 'https://github.com/fixture/instabox-jenkins-plugin.git', GIT_COMMIT: '%s']
                }
                withEnv(['INSTABOX_VERIFY_JOB=verify', 'INSTABOX_RELEASE_CREDENTIALS_ID=fixture-publisher', 'FIXTURE=%s']) {
                    %s
                }
                """.formatted(
                        Base64.getEncoder().encodeToString(Files.readAllBytes(source.resolve("ci/hpi.py"))),
                        sha,
                        source,
                        Files.readString(source.resolve(file)));
    }

    @Test
    public void nativeRetrievalChecksTheNumberedSuccessfulRunAndNeverPublishesByDefault() throws Exception {
        var source = Path.of(".").toRealPath();
        var git = new ProcessBuilder("git", "rev-parse", "HEAD").start();
        assertEquals(0, git.waitFor());
        String sha = new String(git.getInputStream().readAllBytes(), StandardCharsets.US_ASCII).strip();
        assertTrue(sha.matches("[a-f0-9]{40}"));
        jenkins.jenkins.setLabelString("instabox-plugin-build instabox-plugin-release");
        var verify = jenkins.createProject(WorkflowJob.class, "verify");
        verify.addProperty(new ParametersDefinitionProperty(new StringParameterDefinition("SOURCE_SHA", "")));
        String producer = jobScript(source, sha, "Jenkinsfile");
        verify.setDefinition(new CpsFlowDefinition(producer, true));
        var parameter = new StringParameterValue("SOURCE_SHA", sha);
        var accepted = verify.scheduleBuild2(0, new ParametersAction(parameter)).get(90, TimeUnit.SECONDS);
        jenkins.assertBuildStatusSuccess(accepted);
        var archive = accepted.getArtifactManager().root();
        for (String file : new String[] {"target/instabox.hpi", "target/instabox.hpi.sha256"}) {
            try (var bytes = archive.child(file).open()) {
                assertArrayEquals(Files.readAllBytes(source.resolve(file)), bytes.readAllBytes());
            }
        }
        verify.setDefinition(new CpsFlowDefinition(producer + "\nerror('failed after archiving')", true));
        var failed = verify.scheduleBuild2(0, new ParametersAction(parameter)).get(90, TimeUnit.SECONDS);
        jenkins.assertBuildStatus(Result.FAILURE, failed);
        var release = jenkins.createProject(WorkflowJob.class, "release");
        release.addProperty(new ParametersDefinitionProperty(
                new StringParameterDefinition("SOURCE_SHA", ""), new StringParameterDefinition("VERIFY_BUILD", "")));
        String pipeline = jobScript(source, sha, "ci/prerelease.groovy");
        release.setDefinition(new CpsFlowDefinition(pipeline, true));
        for (int i = 0; i < 2; i++) {
            var run = release.scheduleBuild2(0, parameters(sha, accepted.getNumber()))
                    .get(90, TimeUnit.SECONDS);
            jenkins.assertBuildStatusSuccess(run);
            jenkins.assertLogNotContains("Publish prerelease", run);
        }
        var wrong = release.scheduleBuild2(0, parameters("b".repeat(40), accepted.getNumber()))
                .get(90, TimeUnit.SECONDS);
        jenkins.assertBuildStatus(Result.FAILURE, wrong);
        var rejected =
                release.scheduleBuild2(0, parameters(sha, failed.getNumber())).get(90, TimeUnit.SECONDS);
        jenkins.assertBuildStatus(Result.FAILURE, rejected);
        var automated = release.scheduleBuild2(
                        0,
                        new CauseAction(new Cause.RemoteCause("fixture", "replay")),
                        new ParametersAction(
                                parameter,
                                new StringParameterValue("VERIFY_BUILD", "1"),
                                new hudson.model.BooleanParameterValue("PUBLISH", true)))
                .get(90, TimeUnit.SECONDS);
        jenkins.assertBuildStatus(Result.FAILURE, automated);
        jenkins.assertLogContains("authorized manual build", automated);
        var credentials = com.cloudbees.plugins.credentials.SystemCredentialsProvider.getInstance()
                .getCredentials();
        credentials.add(new org.jenkinsci.plugins.plaincredentials.impl.StringCredentialsImpl(
                com.cloudbees.plugins.credentials.CredentialsScope.GLOBAL,
                "fixture-publisher",
                null,
                hudson.util.Secret.fromString("synthetic-publisher")));
        var manual = release.scheduleBuild2(
                        0,
                        new CauseAction(new Cause.UserIdCause()),
                        new ParametersAction(
                                parameter,
                                new StringParameterValue("VERIFY_BUILD", "1"),
                                new hudson.model.BooleanParameterValue("PUBLISH", true)))
                .get(90, TimeUnit.SECONDS);
        jenkins.assertBuildStatusSuccess(manual);
        jenkins.assertLogContains("Release gate reached", manual);
        jenkins.assertLogNotContains("synthetic-publisher", manual);
        // Retention keeps only two builds, so a count alone would miss a rebuild.
        assertEquals(failed.getNumber() + 1, verify.getNextBuildNumber());
        assertEquals(3, accepted.getArtifacts().size());
    }
}
