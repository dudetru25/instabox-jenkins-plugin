package io.jenkins.plugins.instabox;

import static org.junit.Assert.*;

import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.SystemCredentialsProvider;
import hudson.model.ParametersAction;
import hudson.model.ParametersDefinitionProperty;
import hudson.model.StringParameterDefinition;
import hudson.model.StringParameterValue;
import hudson.slaves.SlaveComputer;
import hudson.util.Secret;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.jenkinsci.plugins.plaincredentials.impl.StringCredentialsImpl;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.junit.Rule;
import org.junit.Test;
import org.jvnet.hudson.test.JenkinsRule;

/** One explicitly selected disposable VM. Excluded from the normal Surefire test patterns. */
public class InstaboxLiveIT {
    @Rule
    public JenkinsRule jenkins = new JenkinsRule();

    public InstaboxLiveIT() {
        jenkins.timeout = 1500;
    }

    private static InstaboxProfile profile(String platform) {
        return switch (platform) {
            case "linux" ->
                new InstaboxProfile(
                        "linux",
                        "linux",
                        "universal",
                        2,
                        4096,
                        "/data/instabox-test",
                        "/data/instabox-temp",
                        "java",
                        "java --version && javac --version && git --version",
                        1,
                        10,
                        10,
                        60);
            case "windows" ->
                new InstaboxProfile(
                        "windows",
                        "windows",
                        "windows",
                        4,
                        8192,
                        "C:\\InstaBox Build",
                        "C:\\InstaBox Temp",
                        "C:\\InstaBox Tools\\jdk\\bin\\java.exe",
                        """
                    $root = 'C:\\InstaBox Tools'
                    $null = New-Item -ItemType Directory -Path $root
                    $zip = Join-Path $root 'jdk.zip'
                    $url = 'https://aka.ms/download-jdk/microsoft-jdk-21.0.13.1-1-windows-x64.zip'
                    curl.exe --fail --silent --location --proto '=https' --max-time 240 --output $zip $url
                    if ($LASTEXITCODE -or (Get-FileHash $zip -Algorithm SHA256).Hash -ne
                        '206e1fff36e6651cf3317901f185b66e755b4a4cbac916260b3595444deb5452') { exit 1 }
                    Add-Type -AssemblyName System.IO.Compression.FileSystem
                    [IO.Compression.ZipFile]::ExtractToDirectory($zip, $root)
                    $jdk = @(Get-ChildItem -LiteralPath $root -Directory)
                    if ($jdk.Count -ne 1 -or $jdk[0].Parent.FullName -ne $root) { exit 1 }
                    Rename-Item -LiteralPath $jdk[0].FullName -NewName 'jdk'
                    & "$root\\jdk\\bin\\javac.exe" --version
                    """,
                        1,
                        10,
                        10,
                        360);
            default ->
                throw new IllegalArgumentException("Opt in with -Dinstabox.live=linux or -Dinstabox.live=windows");
        };
    }

    private static byte[] git(String... command) throws Exception {
        var builder = new ProcessBuilder(command);
        builder.environment().remove("INSTABOX_API_KEY");
        var process = builder.start();
        byte[] output = process.getInputStream().readAllBytes();
        assertTrue(process.waitFor(15, TimeUnit.SECONDS));
        assertEquals(0, process.exitValue());
        return output;
    }

    static String pipeline(byte[] source) {
        return """
                timeout(time: 15, unit: 'MINUTES') {
                    node(instaboxAllocate()) {
                        writeFile file: 'InstaboxValidation.java', text: '%s', encoding: 'Base64'
                        int status
                        if (isUnix()) {
                            sh 'set +x; if printenv INSTABOX_API_KEY >/dev/null; then exit 1; fi; javac -d classes InstaboxValidation.java'
                            status = sh(script: 'exit 17', returnStatus: true)
                        } else {
                            bat '@if defined INSTABOX_API_KEY exit /b 1'
                            bat '@"C:\\\\InstaBox Tools\\\\jdk\\\\bin\\\\javac.exe" -d classes InstaboxValidation.java'
                            status = bat(script: '@exit /b 17', returnStatus: true)
                        }
                        if (status != 17 || !fileExists('classes/io/jenkins/plugins/instabox/InstaboxValidation.class')) error('Unexpected compiler result')
                        writeFile file: 'result.txt', text: params.SOURCE_SHA + ' ' + status
                        writeFile file: 'TEST-agent.xml', text: '<testsuite name="agent" tests="1" failures="0" errors="0"><testcase name="compile"/></testsuite>'
                        archiveArtifacts artifacts: 'classes/**/*.class,InstaboxValidation.java,result.txt,TEST-agent.xml', fingerprint: true
                    }
                }
                """.formatted(Base64.getEncoder().encodeToString(source));
    }

    @Test
    public void compileApprovedSourceAndProveRemoval() throws Exception {
        String platform = System.getProperty("instabox.live", "");
        var profile = profile(platform);
        String sha = System.getProperty(
                "instabox.revision", new String(git("git", "rev-parse", "HEAD"), StandardCharsets.US_ASCII).strip());
        assertTrue(sha.matches("[a-f0-9]{40}"));
        byte[] source = git("git", "show", sha + ":src/main/java/io/jenkins/plugins/instabox/InstaboxValidation.java");
        assertTrue(source.length > 0);
        String endpoint = "https://api.instabox.sh";
        String key = System.getenv("INSTABOX_API_KEY");
        assertTrue("Inject an approved test credential", key != null && !key.isBlank());
        var client = new InstaboxClient(endpoint, key);
        // A unique job prevents the provider's idempotency window from crossing test controllers.
        String fixture = "qualification-" + UUID.randomUUID();
        var credential = new StringCredentialsImpl(CredentialsScope.SYSTEM, fixture, null, Secret.fromString(key));
        var credentials = SystemCredentialsProvider.getInstance().getCredentials();
        credentials.add(credential);
        try {
            var cloud = new InstaboxCloud(fixture, endpoint, fixture, 1, List.of(profile));
            jenkins.jenkins.clouds.add(cloud);
            var job = jenkins.createProject(WorkflowJob.class, fixture);
            String workflow = """
                    {"repository":"fixture/agent","branch":"%s","sourceSha":"%s"}
                    """.formatted(platform, sha);
            job.addProperty(new ParametersDefinitionProperty(
                    new StringParameterDefinition("SOURCE_SHA", sha),
                    new StringParameterDefinition("WORKFLOW_CONFIGURATION", workflow)));
            job.setDefinition(new CpsFlowDefinition(pipeline(source), true));
            var action = InstaboxBuildConfiguration.reserveProfile(
                    fixture, fixture, job.getNextBuildNumber(), "SOURCE_SHA", sha, platform);
            String machineName = InstaboxMachineName.forBuild(action.getExpectedNodeName(), workflow, sha);
            assertTrue(
                    "Expected a fresh machine name",
                    client.findByName(machineName).isEmpty());
            var parameters = new ParametersAction(
                    new StringParameterValue("SOURCE_SHA", sha),
                    new StringParameterValue("WORKFLOW_CONFIGURATION", workflow));
            var future = job.scheduleBuild2(0, parameters, action);
            assertNotNull(future);
            WorkflowRun run;
            try {
                run = future.get(16, TimeUnit.MINUTES);
            } finally {
                if (!future.isDone()) future.cancel(true);
                awaitRemoval(action.getExpectedNodeName());
            }
            var report = run.getAction(InstaboxRunAction.class);
            assertNotNull(report);
            assertEquals(run.getExternalizableId(), report.getBuildId());
            assertEquals(action.getExpectedNodeName(), report.getNodeName());
            assertEquals(sha, report.getSourceSha());
            assertEquals(report.getDiagnostic(), "DELETED", report.getCleanup());
            assertTrue(client.get(report.getMachineId()).isEmpty());
            assertTrue(report.getDiagnostic(), report.isSuccessful());
            assertOutputs(run, source, sha);
            System.out.printf(
                    "Verified %s %s run=%s node=%s machine=%s create=%s delete=%s cleanup=%s%n",
                    platform,
                    sha,
                    report.getBuildId(),
                    report.getNodeName(),
                    report.getMachineId(),
                    report.getCreationOperationId(),
                    report.getDeletionOperationId(),
                    report.getCleanup());
        } finally {
            credentials.remove(credential);
        }
    }

    static void assertOutputs(WorkflowRun run, byte[] source, String sha) throws IOException {
        assertArrayEquals(source, read(run, "InstaboxValidation.java"));
        assertEquals(sha + " 17", new String(read(run, "result.txt"), StandardCharsets.US_ASCII));
        assertTrue(read(run, "classes/io/jenkins/plugins/instabox/InstaboxValidation.class").length > 0);
        assertTrue(read(run, "TEST-agent.xml").length > 0);
    }

    private void awaitRemoval(String name) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(5);
        while (jenkins.jenkins.getNode(name) instanceof InstaboxAgent node) {
            if (System.nanoTime() >= deadline) {
                fail("Unresolved test cleanup for " + name + " machine " + node.getMachineId());
            }
            if (node.toComputer() instanceof SlaveComputer computer
                    && node.getRetentionStrategy() instanceof InstaboxRetention retention) {
                retention.retire(computer, node);
            }
            Thread.sleep(5_000);
        }
    }

    private static byte[] read(WorkflowRun run, String path) throws IOException {
        try (var bytes = run.getArtifactManager().root().child(path).open()) {
            return bytes.readAllBytes();
        }
    }
}
