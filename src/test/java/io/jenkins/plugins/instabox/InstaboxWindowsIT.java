package io.jenkins.plugins.instabox;

import static org.junit.Assert.*;

import hudson.model.Result;
import hudson.model.Slave;
import hudson.model.TaskListener;
import hudson.slaves.DelegatingComputerLauncher;
import hudson.slaves.SlaveComputer;
import hudson.tasks.BatchFile;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.jvnet.hudson.test.JenkinsRule;

/** Explicit Windows host check. Runs the production commands on Windows or a Windows checkout through WSL. */
public class InstaboxWindowsIT {
    @Rule
    public JenkinsRule jenkins = new JenkinsRule();

    @Rule
    public TemporaryFolder workspace = new TemporaryFolder(new File("target"));

    private static int run(String command, byte[] input) throws Exception {
        var process = new ProcessBuilder(command.split(" "))
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start();
        try {
            try (var stream = process.getOutputStream()) {
                stream.write(input);
            }
            assertTrue(process.waitFor(25, TimeUnit.SECONDS));
            return process.exitValue();
        } finally {
            process.destroyForcibly();
        }
    }

    /** Supply only the local transport. Jenkins forwards real disconnects to the production launcher. */
    private static final class LocalWindowsLauncher extends DelegatingComputerLauncher {
        private final transient Process process;

        LocalWindowsLauncher(Process process) {
            super(new InstaboxLauncher());
            this.process = process;
        }

        @Override
        public void launch(SlaveComputer computer, TaskListener listener) throws IOException, InterruptedException {
            computer.setChannel(process.getInputStream(), process.getOutputStream(), listener.getLogger(), null);
        }
    }

    @Test
    public void disconnectWhileBuildingReportsFailureAndReleasesTheChildsLock() throws Exception {
        String java = System.getProperty("windowsJava");
        String bash = System.getProperty("windowsBash");
        assertNotNull("Specify the Windows Java 21 executable", java);
        assertNotNull("Specify the Git Bash executable", bash);
        var root = workspace.newFolder("build files").toPath().toAbsolutePath();
        String directory = root.toString();
        if (File.separatorChar != '\\') {
            var convert = new ProcessBuilder("wslpath", "-w", directory).start();
            assertEquals(0, convert.waitFor());
            directory = new String(convert.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        }
        String temp = directory + "\\build temp";
        byte[] empty = new byte[0];
        assertEquals(0, run(InstaboxWindows.prepare(directory, temp, java), empty));
        assertNotEquals(0, run(InstaboxWindows.prepare(directory, temp, directory + "\\missing\\java.exe"), empty));
        byte[] jar = new Slave.JnlpJar("agent.jar").readFully();
        assertNotEquals(0, run(InstaboxWindows.uploadCommand(directory, jar), empty));
        assertNotEquals(0, run(InstaboxWindows.uploadCommand(directory, jar), new byte[jar.length]));
        var transfer = new ProcessBuilder(bash, "-c", InstaboxWindows.uploadCommand(directory, jar))
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start();
        try {
            var input = transfer.getOutputStream();
            input.write(jar);
            input.flush();
            assertTrue("Upload must finish without SSH EOF", transfer.waitFor(25, TimeUnit.SECONDS));
            var receipt = transfer.getInputStream();
            InstaboxWindows.verifyDigest(receipt, jar);
            InstaboxWindows.verifyExit(transfer.exitValue(), receipt);
        } finally {
            transfer.destroyForcibly();
        }
        assertArrayEquals(jar, Files.readAllBytes(root.resolve("agent.jar")));
        String name = "instabox-" + UUID.randomUUID();
        var profile = new InstaboxProfile(
                "windows", "windows", "windows", 4, 8192, directory, temp, java, "git --version", 1, 10, 10, 60);
        var node = new InstaboxAgent(
                name,
                new InstaboxCloud("fixture", "https://provider.invalid", "missing-credential", 1, List.of(profile)),
                profile);
        var process = new ProcessBuilder(bash, "-c", InstaboxLauncher.launchCommand(node))
                .redirectError(ProcessBuilder.Redirect.INHERIT)
                .start();
        try {
            node.setLauncher(new LocalWindowsLauncher(process));
            jenkins.jenkins.addNode(node);
            jenkins.waitOnline(node);
            var computer = node.toComputer();
            assertFalse(computer.isUnix());
            var properties = computer.getSystemProperties();
            assertEquals(directory, properties.get("user.dir"));
            assertEquals(temp, properties.get("java.io.tmpdir"));
            node.markConnected();
            var job = jenkins.createFreeStyleProject();
            job.setAssignedNode(node);
            job.getBuildersList().add(new BatchFile("""
                    @if /I not "%%TEMP%%"=="%s" exit /b 2
                    @powershell.exe -NoProfile -NonInteractive -Command "$ErrorActionPreference='Stop'; $file=[IO.File]::Open('%s\\locked file','CreateNew','Write','None'); Write-Host 'Holding file lock'; Start-Sleep -Seconds 60"
                    """.formatted(temp, directory)));
            var future = job.scheduleBuild2(0);
            var build = future.getStartCondition().get(30, TimeUnit.SECONDS);
            jenkins.waitForMessage("Holding file lock", build);
            assertTrue(Files.exists(root.resolve("locked file")));
            var report = build.getAction(InstaboxRunAction.class);
            assertEquals(build.getExternalizableId(), report.getBuildId());
            assertEquals(name, report.getNodeName());
            assertNull(report.getResult());
            assertEquals(0, run(InstaboxWindows.stop(name + "-other"), empty));
            assertTrue(process.isAlive());
            assertEquals(0, run(InstaboxWindows.stop(name), empty));
            assertTrue(process.waitFor(10, TimeUnit.SECONDS));
            assertNotEquals(0, process.exitValue());
            Files.delete(root.resolve("locked file"));
            var result = future.get(30, TimeUnit.SECONDS).getResult();
            assertTrue(result == Result.FAILURE || result == Result.ABORTED);
            jenkins.waitUntilNoActivity();
            assertEquals(result.toString(), report.getResult());
            assertEquals("Agent connection lost", report.getDiagnostic());
            assertFalse(report.isSuccessful());
            assertTrue(node.isRetiring());
            assertEquals(0, run(InstaboxWindows.stop(name), empty));
        } finally {
            if (process.isAlive()) run(InstaboxWindows.stop(name), empty);
        }
    }
}
