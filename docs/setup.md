# Set up InstaBox agents

Use Jenkins 2.580.2 or newer. The controller and each agent need Java 21 or newer.
The controller must be able to reach the InstaBox API and SSH gateway.

**Upgrading an existing installation?** Stop new allocations, drain the agents
and verify machine deletion first. Replace flat cloud settings in Jenkins and
Configuration as Code with a nonempty `profiles` list. The plugin cannot migrate
old cloud XML or reconstruct old nodes.

## Add the cloud

1. Get `instabox.hpi` from a [verified build](../CONTRIBUTING.md#checks) or a
   [release](https://github.com/dudetru25/instabox-jenkins-plugin/releases).
2. Upload the file under **Manage Jenkins → Plugins → Advanced settings**.
3. Save the InstaBox API key as a **Secret text** credential with **System** scope.
4. Under **Manage Jenkins → Clouds**, add an **InstaBox** cloud. Enter a name,
   the HTTPS API origin without a path, the credential ID and an agent limit of 1–50.
5. Add at least one profile before saving the cloud.

## Check for plugin updates

**Manage Jenkins** shows administrators a link when a newer
[GitHub release](https://github.com/dudetru25/instabox-jenkins-plugin/releases/latest)
includes the HPI and checksum. The controller checks public metadata at
`api.github.com` one minute after startup and daily thereafter. It sends no
InstaBox credentials and never downloads or installs the update.

Disable **InstaBox plugin updates** in the Jenkins administrative monitors
settings to stop these checks. If GitHub is unavailable, check the release
page directly. Before uploading an update, download both files and run
`shasum -a 256 -c instabox.hpi.sha256` in their directory.

## Add a profile

These examples assume Git and Java 21 are on `PATH`. The initialization command
checks Java. If the template lacks a required tool, install it during initialization.
Keep credentials and signing keys out of templates and commands.

| Setting | Linux | Windows Server 2025 |
| --- | --- | --- |
| Name | `linux` | `windows` |
| Labels | `linux-build instabox` | `windows-build instabox` |
| Template | `universal` | `windows` |
| vCPUs / memory in MiB | `2` / `4096` | `4` / `8192` |
| Remote agent directory | `/data/jenkins-work` | `C:\Jenkins Work` |
| Temporary directory | `/data/jenkins-temp` | `C:\Jenkins Temp` |
| Java executable | `java` | `java` |
| Initialization command | `java --version` | `java --version` |

Give each profile a distinct name and at least one label unique within the cloud.
Separate labels with spaces. Use dedicated, writable absolute paths for both
directories. To pin a template, use `id@version`.

For [Mac reservations](https://instabox.sh/docs/machines/macos), select
`macos` or a pinned `macos@version`, a dedicated label and **Allow per-minute
Mac reservations**. Leave CPU, memory and disk resize at zero. Use writable
POSIX directories and Java 21. Only a build with an approved profile reservation
can allocate a Mac. Queue demand and snapshots cannot start one. Existing
profiles stay off until an administrator opts in. The plugin requests per-minute
billing only and never accepts a minimum lease.

Choose a size available to your workspace or set both CPU and memory to `0`
for provider defaults.

[Windows agents](https://instabox.sh/docs/machines/windows) run headless.
Choose 4, 8 or 16 vCPUs with 2 GiB per vCPU for explicit sizing.
Initialization runs in noninteractive PowerShell. The plugin checks Windows Server
2025, Git, Java and both writable directories before launching over Git Bash.
You can also specify an absolute path to `java.exe`.
The plugin sends the agent JAR through the InstaBox command API and checks the
file size and SHA-256 digest before starting the SSH session. Windows agents
use Jenkins Remoting text mode.
Keep the resized disk at `0`. A Windows disk grows only while its machine is stopped.

## Set limits

| Setting | Example | Allowed values |
| --- | --- | --- |
| Resized disk (GiB) | `0` | `0` keeps the included disk. On Linux, set 21–1024 to grow it before initialization. |
| Profile agent limit | `0` | `0` shares the cloud limit. Set 1–50 to cap this profile. |
| Runtime (minutes) | `30` | 5–120 from the first connection. |
| Provisioning timeout (minutes) | `10` | 1–60 from node creation. |
| Bootstrap timeout (seconds) | `300` | 1–600 for the initialization command. |

Save the cloud and use the [Pipeline examples](pipelines.md) to select an agent.
