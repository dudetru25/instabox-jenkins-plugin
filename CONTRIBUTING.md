# Contributing

Treat every commit as future public content, including Git history.
Keep credentials, internal hostnames, account identifiers, private repository references, and operational logs out of the repository.
Use synthetic examples and Jenkins credential references.
Ignore rules do not replace content review.

## Implementation

Use Jenkins extension points for provisioning, agent connections, and retention.
Keep the InstaBox API client separate from Jenkins lifecycle integration.
Keep deployment-specific settings outside the plugin source.
Do not move private orchestration scripts into this repository.

Persist ownership and provisioning identity before external mutations.
Reconcile uncertain responses before retrying machine creation.
Report API, connection, and cleanup failures explicitly.
Never delete a machine without verified ownership.

## Checks

Run `bash ci/check.sh` from the repository root with Git, Maven, Python 3.9 or
newer and Java 21. It tests package validation, runs Maven `clean verify`,
checks the source revision and writes `target/instabox.hpi.sha256` for the HPI.
Run `mvn spotless:apply` to format Java and XML before verification.

Configure the [Jenkinsfile](Jenkinsfile) as a Pipeline from the approved SCM
revision. Manual and automatic checks use the same job. Set `SOURCE_SHA` to the
full lowercase commit ID. Use a Linux worker labeled `instabox-plugin-build`
with the toolchain above. The job starts with a clean checkout and retains
test reports on failure. Only a verified package and checksum are archived.
Source selection, discovery, duplicate admission and final status reporting
belong to the controller. [ci/jenkins.json](ci/jenkins.json) carries the check
command, local-first Linux profile, repository policy and artifact paths.
Keep release credentials off this job and all pull request workers.

After a successful local build, run `mvn -Dtest=InstaboxPackageIT test`.
It copies the built pair through a temporary Jenkins instance and runs the
prerelease Pipeline in check-only mode. The test uses local fixtures for SCM
and approval and makes no release.

Keep commits focused. Include regression coverage with each change.
Before public release, select a license and review the complete Git history and release artifacts.

## Prereleases

Configure [ci/prerelease.groovy](ci/prerelease.groovy) as a separate Pipeline
from protected `main`. Restrict build, replay and configuration permissions to
approved publishers. Disable automatic triggers. Use the Copy Artifact and
Credentials Binding plugins and a dedicated `instabox-plugin-release` worker
with Git, Python and the GitHub CLI. Keep this worker separate from build jobs.
Set `INSTABOX_VERIFY_JOB` to the trusted main verification job. Grant the
prerelease job read access to its archived artifacts. Set
`INSTABOX_RELEASE_CREDENTIALS_ID` to a scoped Secret text credential with
permission to create releases in this repository.

Select the full `SOURCE_SHA` and its successful Jenkins build number
`VERIFY_BUILD`. The job accepts only the latest stable build for that revision.
It reads the archived pair and verifies the manifest and stored checksum before
binding the publisher credential. Leave `PUBLISH` off to check the package.
Enable it only for an approved manual prerelease of the current main commit.
The publisher checks the tag and both asset digests before accepting a replay.
A partial or conflicting release requires operator reconciliation.
The job does not change the Maven version or publish to the Jenkins update center.

## Agent qualification

The standard check uses local fixtures. To test the Windows launch and shutdown
commands on Windows or WSL, supply the Windows Java 21 executable and a Git Bash
executable reachable by Maven, then run
`mvn -Dtest=InstaboxWindowsIT "-DwindowsJava=$WINDOWS_JAVA" "-DwindowsBash=$WINDOWS_BASH" test`.
A temporary Jenkins controller runs a Windows build from a path with spaces.
The test stops the agent while its child holds a file lock and checks that
Jenkins reports the disconnect and the file can be removed.

Live tests create billable machines. Obtain approval and inject a scoped
`INSTABOX_API_KEY` into an isolated test process through a secret manager.
Run one platform at a time with `mvn -Dtest=InstaboxLiveIT -Dinstabox.live=linux test`
or `mvn -Dtest=InstaboxLiveIT -Dinstabox.live=windows test`. Use a local Git checkout.
Each test starts a temporary Jenkins controller, admits a unique build and
compiles a tracked Java source file from HEAD. It checks command status, archives
the file and outputs, then verifies the matching delete operation and absence.
The Windows test installs a checksum-pinned Microsoft JDK only on its disposable VM.
If cleanup times out, reconcile the exact machine ID before retrying.
Keep credentials, operational evidence and machine IDs out of the repository.

### Qualify a 200 GiB Linux profile

1. Check the workspace plan, allowed CPU and memory pairs, and disk quota.
2. Use a dedicated cloud with exactly one Linux profile and explicit CPU and
   memory ceilings. Reserve its label for qualification. A 200 GiB resize setting
   also grows agents created through that label. The runtime limit is 5 to 120
   minutes and includes the resize wait and agent initialization.
3. Put the agent workspace and temporary directory under the writable data mount.
4. Use trusted admission to request `diskGiB: 200` for an approved snapshot.
   Verify the provider reports 200 GiB and the guest workspace uses `/data`.
   Record usable bytes and peak demand. Measure how long resize readback takes.
5. Check that the build archives its outputs and retires its own allocation.
   Record the native run, provider cleanup and HPI checksum with the result.

See [per-request machine configuration](README.md#per-request-machine-configuration)
for resize behavior. The plugin allows up to five minutes for provider readback
before agent initialization.

The Java tests exercise the 200 GiB request and retry against a fixture API.
They do not read the filesystem of a live agent. Use a bounded, approved
allocation for that proof. When replacing an installed plugin, retain its
exact package and configuration for rollback. Require the replacement package's
`Implementation-Build` and checksum to match the accepted build.

Use the [provider storage guide](https://instabox.sh/docs/machines/storage) and
[account limits](https://instabox.sh/docs/account/limits) for current entitlements.
The Linux profile does not qualify the separate
[macOS lease](https://instabox.sh/docs/machines/macos) API.

### Source provenance

`ci/check.sh` validates the requested `SOURCE_SHA` when supplied, then writes
the full source revision into the HPI through Maven archive metadata.
Git archives use `.git_archival.txt`, expanded by `export-subst`.
Archives without an expanded full revision fail before Maven runs.
The script checks the resulting manifest and writes `target/instabox.hpi.sha256`.
Local builds with source changes remain development artifacts and cannot prove
that their bytes came from an immutable committed tree.

## Migration and failures

Flat cloud XML migrates to one `legacy` profile with its labels, capacity, and
optional disk growth. Existing nodes retain their original launch settings.
Uncertain creates replay the saved request bytes and idempotency key.
The former creation disk setting must remain 20 GiB. Use profile disk growth for
larger disks. New create requests omit disk size and provider pause settings.

Deprecated flat getters and the old cloud constructor remain available for one
unchanged `legacy` profile. Operators managing custom or multiple profiles must
use `getProfiles()` and the profile constructor. Migrate external Configuration
as Code files separately. XML migration does not rewrite YAML. Rollback requires
the matching reviewed configuration as well as the older plugin.

Provider rejections delay the affected profile for one minute. A preparation
command that fails, times out, or truncates its output stops new provisioning for
that profile. Correct the settings and save the cloud to retry. These diagnostics
are in memory, so a controller restart also permits a new attempt.

Cleanup failures retain ownership and retry. Unresolved creates older than the
provider's seven-day idempotency window need operator reconciliation. Check the
provider before removing an ownership record. Keep initialization small and run
larger SDK setup as logged, admitted build steps.
