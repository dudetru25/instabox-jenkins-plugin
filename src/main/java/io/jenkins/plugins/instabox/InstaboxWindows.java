package io.jenkins.plugins.instabox;

import java.io.IOException;
import java.io.StreamCorruptedException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.Set;

/** The Windows template runs setup via PowerShell and Remoting through Git Bash over SSH. */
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

    // The command API accepts at most 1 MiB of UTF-8 stdin. Send the controller's bytes
    // as text and verify the whole file before opening the SSH channel for Remoting.
    static void upload(InstaboxClient client, String machineId, String directory, byte[] jar)
            throws IOException, InterruptedException {
        if (jar.length == 0) throw new IllegalArgumentException("The Windows agent is empty");
        String work = path(directory);
        int offset = 0;
        while (offset < jar.length) {
            int end = offset + Math.min(512 * 1024, jar.length - offset);
            String input = Base64.getEncoder().encodeToString(Arrays.copyOfRange(jar, offset, end));
            String command = powershell("""
                    $path = '@WORK@\\agent.jar'
                    $chars = [char[]]::new(@CHARS@)
                    if ([Console]::In.ReadBlock($chars, 0, $chars.Length) -ne $chars.Length) { exit 1 }
                    $bytes = [Convert]::FromBase64CharArray($chars, 0, $chars.Length)
                    if ($bytes.Length -ne @LENGTH@) { exit 1 }
                    $file = [IO.File]::Open($path, '@MODE@', 'Write', 'None')
                    try {
                        if ($file.Length -ne @OFFSET@) { exit 1 }
                        $file.Position = @OFFSET@
                        $file.Write($bytes, 0, $bytes.Length)
                        if ($file.Length -ne @END@) { exit 1 }
                    } finally { $file.Dispose() }
                    if (@END@ -eq @SIZE@) {
                        [Console]::Out.Write((Get-FileHash -LiteralPath $path -Algorithm SHA256).Hash.ToLowerInvariant())
                    }
                    """.replace("@WORK@", work)
                    .replace("@MODE@", offset == 0 ? "Create" : "Open")
                    .replace("@OFFSET@", Integer.toString(offset))
                    .replace("@CHARS@", Integer.toString(input.length()))
                    .replace("@LENGTH@", Integer.toString(end - offset))
                    .replace("@END@", Integer.toString(end))
                    .replace("@SIZE@", Integer.toString(jar.length)));
            String expected = end == jar.length ? InstaboxClient.digest(jar) : "";
            String receipt = client.execute(machineId, command, 30, input);
            if (!receipt.equals(expected) && !receipt.equals(expected + "\n") && !receipt.equals(expected + "\r\n")) {
                throw new StreamCorruptedException("Windows agent receipt missing or incorrect");
            }
            offset = end;
        }
    }

    private static String marker(String name) {
        if (!name.matches("[a-z0-9-]{1,63}")) throw new IllegalArgumentException("Invalid node name");
        return "-Dinstabox.node=" + name;
    }

    static String launch(String name, String directory, String temporary, String java) {
        return "cd '" + path(directory) + "' && export MSYS2_ARG_CONV_EXCL='*' TMP='" + path(temporary)
                + "' TEMP='" + temporary + "' TMPDIR='" + temporary + "' && exec '" + javaPath(java)
                + "' '" + marker(name) + "' '-Djava.io.tmpdir=" + temporary + "' -jar agent.jar -text -workDir '"
                + directory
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
