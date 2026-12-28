package io.jenkins.plugins.instabox;

import com.trilead.ssh2.ChannelCondition;
import com.trilead.ssh2.Connection;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import jenkins.util.Timer;

/** The Windows template exposes Git Bash over SSH. Keep remoting's binary streams out of PowerShell. */
final class InstaboxWindows {
    private InstaboxWindows() {}

    static boolean matches(String template) {
        return template.equals("windows") || template.startsWith("windows@");
    }

    static void validateSize(int cpu, int memory) {
        if (cpu == 0 && memory == 0) return;
        if (!Set.of(4, 8, 16).contains(cpu) || memory != cpu * 2048) {
            throw new IllegalArgumentException("Select a supported Windows CPU and memory pair");
        }
    }

    static String path(String value) {
        if (value == null || !value.matches("[A-Za-z]:\\\\.+")) {
            throw new IllegalArgumentException("Use a dedicated Windows drive path");
        }
        for (String part : value.substring(3).split("\\\\", -1)) {
            if (!part.matches("[A-Za-z0-9_(). -]+")
                    || !part.equals(part.strip())
                    || part.endsWith(".")
                    || part.matches("(?i)(con|prn|aux|nul|com[1-9]|lpt[1-9])(?:\\..*)?")) {
                throw new IllegalArgumentException("Invalid Windows path component");
            }
        }
        return value;
    }

    static String javaPath(String value) {
        if ("java".equals(value) || "java.exe".equalsIgnoreCase(value)) return value;
        if (!path(value).toLowerCase(java.util.Locale.ROOT).endsWith("\\java.exe")) {
            throw new IllegalArgumentException("A Windows Java executable is required");
        }
        return value;
    }

    private static String powershell(String script) {
        String body = "$ErrorActionPreference = 'Stop'\n$ProgressPreference = 'SilentlyContinue'\n" + script;
        return "powershell.exe -NoLogo -NoProfile -NonInteractive -EncodedCommand "
                + Base64.getEncoder().encodeToString(body.getBytes(StandardCharsets.UTF_16LE));
    }

    static String initialize(String command) {
        return powershell("""
                if ($PSVersionTable.PSVersion.Major -lt 5 -or $env:PROCESSOR_ARCHITECTURE -ne 'AMD64' -or
                    (Get-CimInstance Win32_OperatingSystem).Caption -notlike '*Windows Server 2025*') { exit 1 }
                & {
                @INITIALIZE@
                }
                if (!$? -or $LASTEXITCODE) { exit 1 }
                """.replace("@INITIALIZE@", command));
    }

    static String prepare(String directory, String temporary, String java) {
        return powershell("""
                $null = Get-Command git.exe -CommandType Application
                $version = & '@JAVA@' --version
                if ($LASTEXITCODE -ne 0 -or !($version -join ' ' -match '^(?:openjdk|java) (\\d+)\\b') -or
                    [int]$Matches[1] -lt 21) { exit 1 }
                foreach ($dir in @('@WORK@','@TEMP@')) {
                    $null = [IO.Directory]::CreateDirectory($dir)
                    $probe = [IO.Path]::Combine($dir, [IO.Path]::GetRandomFileName())
                    [IO.File]::Open($probe, 'CreateNew', 'Write', 'None').Dispose()
                    [IO.File]::Delete($probe)
                }
                """.replace("@JAVA@", javaPath(java))
                .replace("@WORK@", path(directory))
                .replace("@TEMP@", path(temporary)));
    }

    static String uploadCommand(String directory, byte[] jar) {
        return powershell("""
                $path = '@WORK@\\agent.jar'
                $file = [IO.File]::Open($path, 'Create', 'Write', 'None')
                try {
                    $source = [Console]::OpenStandardInput()
                    $buffer = [byte[]]::new(65536)
                    $remaining = @SIZE@
                    while ($remaining -gt 0) {
                        $count = $source.Read($buffer, 0, [Math]::Min($buffer.Length, $remaining))
                        if ($count -eq 0) { exit 1 }
                        $file.Write($buffer, 0, $count)
                        $remaining -= $count
                    }
                } finally { $file.Dispose() }
                $digest = (Get-FileHash -LiteralPath $path -Algorithm SHA256).Hash.ToLowerInvariant()
                if ((Get-Item -LiteralPath $path).Length -ne @SIZE@ -or $digest -cne '@DIGEST@') { exit 1 }
                [Console]::Out.Write($digest)
                """.replace("@WORK@", path(directory))
                .replace("@SIZE@", Integer.toString(jar.length))
                .replace("@DIGEST@", InstaboxClient.digest(jar)));
    }

    static void upload(Connection connection, String directory, byte[] jar) throws IOException, InterruptedException {
        var session = connection.openSession();
        var deadline = Timer.get().schedule(session::close, 90, TimeUnit.SECONDS);
        try {
            session.execCommand(uploadCommand(directory, jar));
            session.pipeStderr(OutputStream.nullOutputStream());
            // A gateway may not forward SSH EOF. Keep the channel open until the receiver verifies the file.
            var input = session.getStdin();
            input.write(jar);
            input.flush();
            session.waitForCondition(ChannelCondition.EXIT_STATUS | ChannelCondition.CLOSED, 90_000);
            verifyUpload(session.getExitStatus(), session.getStdout(), jar);
        } finally {
            deadline.cancel(false);
            session.close();
        }
    }

    static void verifyUpload(Integer status, InputStream receipt, byte[] jar) throws IOException {
        if (!Integer.valueOf(0).equals(status)) throw new IOException("Windows agent upload did not complete");
        String digest = InstaboxClient.digest(jar);
        if (!digest.equals(new String(receipt.readNBytes(digest.length() + 1), StandardCharsets.US_ASCII))) {
            throw new IOException("Windows agent upload was not verified");
        }
    }

    private static String marker(String name) {
        if (!name.matches("[a-z0-9-]{1,63}")) throw new IllegalArgumentException("Invalid node name");
        return "-Dinstabox.node=" + name;
    }

    static String launch(String name, String directory, String temporary, String java) {
        return "cd '" + path(directory) + "' && export MSYS2_ARG_CONV_EXCL='*' TMP='" + path(temporary)
                + "' TEMP='" + temporary + "' TMPDIR='" + temporary + "' && exec '" + javaPath(java)
                + "' '" + marker(name) + "' '-Djava.io.tmpdir=" + temporary + "' -jar agent.jar -workDir '" + directory
                + "'";
    }

    static String stop(String name) {
        return powershell("""
                $tag = [regex]::Escape('@MARKER@')
                $owned = @(Get-CimInstance Win32_Process -Filter "Name='java.exe'" |
                    Where-Object { $_.CommandLine -match "(?:^|\\s)$tag(?:\\s|$)" })
                if ($owned.Count -gt 1) { exit 1 }
                if ($owned.Count -eq 1) {
                    & "$env:SystemRoot\\System32\\taskkill.exe" /PID $owned[0].ProcessId /T /F
                    if ($LASTEXITCODE) { exit 1 }
                }
                """.replace("@MARKER@", marker(name)));
    }
}
