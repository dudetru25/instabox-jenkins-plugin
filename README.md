# InstaBox Jenkins Plugin

A Jenkins cloud plugin project for disposable build agents on [InstaBox](https://instabox.sh/).

The intended integration uses Jenkins's queue and agent lifecycle, with the InstaBox API handling machine creation and deletion.
Jenkins remains responsible for build execution, logs, artifacts, and results.

## Scope

- Provision agents for unmet queue demand, including cloud-only builds with no existing agents.
- Preserve provisioning identity across retries and controller restarts.
- Delete owned machines after completion, cancellation, or failed startup.
- Configure credentials, capacity, and machine templates through Jenkins.

The plugin provisions one executor per disposable machine. Each machine uses the
labels and settings of one administrator-owned profile.
Each node persists its provisioning identity before creation. It saves the returned
machine and operation IDs, then waits for creation to finish before preparing the agent.
Repeated launches reconcile the same operation and reuse the provider idempotency key. The machine is deleted after
its first build, an idle interval, startup failure, or its configured runtime limit.
Cleanup errors retain the Jenkins node and retry; they do not silently discard ownership.

Configure an HTTPS API origin, a Jenkins secret-text credential ID, a total agent
limit, and one or more profiles under Clouds. Each profile defines:

- A name and space-separated label atoms. Every profile needs at least one label unique within its cloud.
- A provider template reference, optionally pinned with `id@version`.
- vCPUs and memory in MiB. Set both to zero for the provider default, or set both to an allowed workspace size.
- Dedicated absolute POSIX agent and temporary directories, and `java` or an absolute Java executable path.
- An initialization command, provisioning timeout, bootstrap timeout, and runtime limit.
- An optional profile agent limit. Zero uses the shared cloud limit.

The initialization command must prepare Java 21 or newer. It runs as the provider's
machine user and must not contain credentials. The SSH gateway host key is checked
against the fingerprint returned by the authenticated API. The API also selects
the gateway hostname; it can differ from the API origin. Agent JVM and build
temporary files use the configured temporary directory. Use the provider's writable
persistent disk for staging when its `/tmp` filesystem is small.

Profiles are evaluated in configured order. The first match owns the request.
When that profile is full or in rejection backoff, the request stays queued.
It does not spill into a later matching profile. Active machines and pending
provisions both count toward the shared cloud limit. Removing a profile does
not remove the ownership settings saved on an existing node.

The shared agent limit applies to one configured cloud. Separate clouds have
independent limits, even when they share credentials. Put profiles in the same
cloud when they need one aggregate machine limit. Cross-cloud limits remain a
site admission responsibility.

### Repository lanes

Use native Jenkinsfile stage agents or sequential `node` blocks. These example
label expressions assume administrators assign the matching capability labels:

| Expression | Eligible workers |
| --- | --- |
| `android-build && (homelab \|\| cloud)` | Matching homelab or cloud agents |
| `android-build && cloud` | Matching cloud agents |
| `android-build && cloud && instabox` | Matching InstaBox agents |
| `android-device && cloud && instabox` | InstaBox Android device-test agents |

`cloud`, `instabox`, and workload labels are conventions, not built-in Jenkins
labels. Put a workload label in every lane request. Labels control eligibility,
not access permissions or provider priority. A cloud-only request can provision
its first agent without consuming homelab capacity. Jenkins retains scheduling,
logs, artifacts, and results. The plugin does not route to other cloud plugins.

Labels allocate eligible agents; they do not reserve shared CPU or memory budgets.
Sites requiring resource admission must enter their trusted Pipeline path before
executing workloads. The site integration owns recipe parsing, pinned runtime
setup, workload CPU/memory/swap enforcement, cleanup reserves, and result reporting.
A larger VM can host a smaller admitted workload budget. Adding a profile does
not install that runtime or connect it to the site's admission controls.

Compile Android APK/AAB artifacts on a Linux build profile. Archive or stash the
APK, release that agent, then retrieve the APK on an Android device-test profile.
The Android template is a testing runtime, not a replacement for the Linux build
lane. Keep those agent allocations sequential so they also work with a total
agent limit of one. Wait for Android boot readiness in the repository's test steps.

Future Mac profiles use the same queue and lifecycle. Enable one only after the
provider supplies a usable template and confirms compatible create, exec, files,
SSH, expiry, and Java behavior. Configurable POSIX paths and launch commands
prepare that route. They do not prove Mac or iOS support.

### Provisioning and migration

New requests omit disk size and provider pause settings. InstaBox selects its
included disk and plan defaults. Jenkins starts the runtime limit at the first agent connection,
and provider deletion expiry also bounds machines after controller loss. Disk
resize is not implemented. The provider remains authoritative for allowed
templates and CPU/memory pairs. Rejections are visible in cloud configuration
and delay provisioning for that profile by one minute.

A completed preparation command that fails, times out, or has truncated output
stops automatic provisioning for that profile. Existing machines retain their
owned cleanup path, and other profiles remain available. Correct the preparation
settings and save the cloud configuration to retry. These failure records are
in memory, so a controller restart also permits a new attempt. A successful
connection clears temporary backoff diagnostics but does not clear a preparation
block raised by another launch. Keep initialization minimal; run larger toolchain
setup in admitted build steps with logs and cleanup time.

An uncertain create retains its node and exact request for a later launch retry.
Cancellation reconciles the same identity before owned deletion. Cleanup never
releases an unresolved ownership record merely because a listing is empty.
After the provider's seven-day idempotency window expires, unresolved records
require operator reconciliation. Never remove them without checking ownership.

Existing flat cloud XML migrates to one `legacy` profile with its original label
and limits. Existing nodes keep their launch and ownership settings. In-flight
nodes reconstruct the previous request format so upgrades preserve idempotency.
The former disk field is no longer configurable. New machines use the included
provider disk. Update external Configuration as Code files to the profile model
before applying them. XML migration does not rewrite external YAML.

Existing operator scripts can keep the deprecated flat getters and constructor
for an unchanged `legacy` profile. Redundant slashes in legacy directories are
normalized. Unsupported legacy disk sizes fail explicitly instead of becoming
the provider default. Saving an unchanged legacy profile preserves readback.
Operators managing multiple profiles or custom launch settings must use
`getProfiles()` and the profile-based constructor. Flat access fails explicitly
when it would discard those settings. Migrate these scripts with external YAML
before adopting profile-based configuration. No site configuration changes are
made by installing the plugin alone.

Profile XML is a forward migration. A plugin rollback also requires its matching
reviewed cloud configuration from source control. Retaining an older HPI does not
restore the earlier flat configuration.

Controller restart recovery retains provisioning identity and owned-resource
cleanup. Active Pipeline resumption on a used agent is outside this iteration's
contract. Used agents stop accepting tasks after reconnect. Retried builds must
use a fresh allocation and restore their inputs through checkout or artifacts.

An optional resized disk size grows the owned machine's `/data` disk after startup,
before initialization and agent connection. Set it to zero to retain the creation
size. A nonzero value must exceed the creation size. Provisioning fails if the
provider rejects the resize or does not report the requested size within five minutes.

Provider credentials stay on the controller. Machines receive no personal vault or
provider secret injection. Machine creation and API operations use bounded deadlines.
The API must remain reachable for cleanup; provider expiry supplies a further bound.

Build and test with `bash ci/check.sh` on an admitted CI worker. The output is
`target/instabox.hpi`. The Maven checks accept a tracked-source archive and do not
require Git credentials or a `.git` directory on the build agent. The Jenkinsfile uses the administrator-selected
`INSTABOX_PLUGIN_CI_LIBRARY` integration to enter the site's existing admission route.
Install the HPI through Jenkins's plugin manager, then configure the cloud under Clouds.

This implementation requires Jenkins 2.580.2 and Java 21. It does not migrate
unrelated agents or choose execution policy for other projects.

## Development

Read [CONTRIBUTING.md](CONTRIBUTING.md) before making changes.
This is an independent project, not an official Jenkins or InstaBox product.
No open-source license has been selected. Select a license before public release.
