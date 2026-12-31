package io.jenkins.plugins.instabox;

import static org.junit.Assert.*;

import hudson.model.Label;
import hudson.slaves.Cloud.CloudState;
import java.util.List;
import org.junit.Test;

public class InstaboxCloudConfigurationTest {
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
                    () -> new InstaboxCloud("fixture", endpoint, "fixture", 1, List.of(profile("build", "build", 0))));
        }
        for (String template : List.of("", "ci template", "ci/other", "CI", "ci;id", "a".repeat(129))) {
            assertThrows(IllegalArgumentException.class, () -> linuxProfile(template, "/data/fixture", 2, 4096, 15));
        }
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
    public void macRunnersCannotBeConfiguredAsNativeAgents() {
        for (var invalid : List.of(
                profile("build", "linux instabox-macos", 1),
                windowsProfile("INSTABOX-MACOS-LARGE windows", "C:\\Build", 4, 8192),
                linuxProfile("macos", "/work/agent", 2, 4096, 15),
                linuxProfile("macos@2026.1", "/work/agent", 2, 4096, 15))) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> new InstaboxCloud("fixture", "https://provider.invalid", "fixture", 1, List.of(invalid)));
        }
        var crossCompiler = profile("build", "linux macos-cross-compiler", 1);
        assertEquals(
                List.of(crossCompiler),
                new InstaboxCloud("fixture", "https://provider.invalid", "fixture", 1, List.of(crossCompiler))
                        .getProfiles());
    }

    @Test
    public void windowsProfilesAcceptDedicatedDrivePathsAndOnlyHeadlessSupportedSizes() {
        String directory = "C:\\Build Files\\Jenkins";
        for (int cpu : List.of(0, 4, 8, 16)) {
            var windows = windowsProfile("windows-build", directory, cpu, cpu * 2048);
            assertEquals(directory, windows.getRemoteFs());
            assertEquals("C:\\Program Files\\Java\\bin\\java.exe", windows.getJavaExecutable());
            assertEquals("D:\\Build Temp", windows.getTempDirectory());
            windows.setResizeDiskGiB(0);
            assertThrows(IllegalArgumentException.class, () -> windows.setResizeDiskGiB(100));
        }
        for (String unsafe : List.of(
                "C:\\",
                "C:relative",
                "\\\\host\\share",
                "/work/linux",
                "C:\\a\\..\\b",
                "C:\\bad.\\work",
                "C:\\NUL.log",
                "C:\\temp:stream",
                "C:\\'x'",
                "C:\\a;exit",
                "C:\\$Path",
                "C:\\bad\nline",
                "C:\\file | exit",
                "C:\\%TEMP%",
                "C:\\a\\\\b")) {
            assertThrows(unsafe, IllegalArgumentException.class, () -> windowsProfile("windows", unsafe, 4, 8192));
        }
        for (String unsupported : List.of("windows desktop", "windows-interactive", "Desktop.UI")) {
            assertThrows(IllegalArgumentException.class, () -> windowsProfile(unsupported, directory, 4, 8192));
        }
        assertThrows(IllegalArgumentException.class, () -> windowsProfile("windows", directory, 2, 4096));
        assertThrows(IllegalArgumentException.class, () -> windowsProfile("windows", directory, 8, 8192));
        assertThrows(IllegalArgumentException.class, () -> windowsProfile("windows", directory, 32, 65536));
    }

    static InstaboxProfile windowsProfile(String labels, String directory, int cpu, int memory) {
        return new InstaboxProfile(
                "windows-worker",
                labels,
                "windows",
                cpu,
                memory,
                directory,
                "D:\\Build Temp",
                "C:\\Program Files\\Java\\bin\\java.exe",
                "Get-Command git.exe -ErrorAction Stop",
                1,
                45,
                10,
                120);
    }

    static CloudState cloudState(String expression) {
        return new CloudState(expression == null ? null : Label.get(expression), 0);
    }

    static InstaboxProfile linuxProfile(String template, String directory, int cpus, int memory, int minutes) {
        return new InstaboxProfile(
                "linux",
                "fixture-linux",
                template,
                cpus,
                memory,
                directory,
                directory + "/tmp",
                "java",
                "java -version",
                0,
                minutes,
                10,
                300);
    }

    static InstaboxCloud configuredCloud(String name) {
        var profile = linuxProfile("ci", "/data/fixture-agent", 8, 16384, 60);
        profile.setResizeDiskGiB(200);
        return new InstaboxCloud(name, "https://provider.invalid", "fixture-credential", 1, List.of(profile));
    }

    static InstaboxProfile profile(String name, String labels, int cap) {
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
}
