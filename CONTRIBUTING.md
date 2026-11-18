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

Run `bash ci/check.sh` locally with the standard toolchain or on an approved Jenkins worker.
It requires Git, Maven, Python 3.9 or newer, and Java 21. It checks the package bridge, then
runs Maven `clean verify` and produces `target/instabox.hpi`.

The existing Jenkins parent supplies Spotless for Java and XML. Run
`mvn spotless:apply` with Java 21 to format edits. Normal verification checks formatting.

The Jenkinsfile uses standard Jenkins steps by default. Configure a Pipeline from
SCM for this repository's `main` branch and add a string parameter named `SOURCE_SHA`.
Provide a Linux worker labeled `instabox-plugin-build` with Maven and the required
runtimes. The Pipeline checks the selected checkout against `SOURCE_SHA` before
building, archives the HPI and test reports, and cleans its workspace.
Keep live API checks opt-in, bounded, and limited to owned synthetic resources.
Keep API credentials out of test fixtures, logs, and artifacts.

Keep commits focused. Include the behavior change and its required regression coverage.
Before public release, select a license and review the complete Git history and release artifacts.

## Packaged builds

The GitHub package workflow collects the primary check after a trusted successful
commit status for the current `main` head. It never submits or cancels that check.
Configure these bindings before enabling automatic collection:

| Binding | Type | Value |
| --- | --- | --- |
| `JENKINS_PACKAGE_ENABLED` | Variable | Set to `true` after exact-source status and HTTPS artifact collection pass acceptance. |
| `JENKINS_URL` | Variable | HTTPS Jenkins root URL. |
| `JENKINS_STATUS_CONTEXT` | Variable | Exact commit status context written by the trusted reporter. |
| `JENKINS_REPORTER_ID` | Variable | Numeric GitHub user ID of that status reporter. Required for status observation. |
| `JENKINS_AUTH` | Secret | Read-only `username:API-token` for numbered build metadata and artifact reads. |

Use a scoped service identity. Do not use controller administrator credentials.
The workflow accepts only a successful native Jenkins run with the same `SOURCE_SHA`
parameter and an archived `target/instabox.hpi` whose manifest `Implementation-Build`
equals that SHA. It computes the downloadable checksum from those same HPI bytes.
Missing bindings fail explicitly on a manual run. Automatic collection stays off
until enabled. Status events must match the configured context and reporter and
the current `main` commit; they do not select checkout code from the event commit.

GitHub Actions transfers packages without running Maven or allocating a worker.
The read-only identity needs Jenkins and item read access on the plugin job.
The HTTPS access route must permit GET requests to that job's numbered build
`api/json` and `artifact/target/instabox.hpi` paths. Login redirects fail closed;
environment proxy settings are not used. Observer timeouts and cancellation do
not alter the primary run.

A manual request observes the existing primary check when
`JENKINS_USE_SITE_ADMISSION=true`. Missing or pending status waits within a bounded
deadline; failure, invalid status, source mismatch and timeout fail explicitly.
Otherwise, the explicit manual request submits a standard build using these
additional bindings, separate from the read-only package identity:

| Binding | Type | Value |
| --- | --- | --- |
| `JENKINS_JOB_URL` | Variable | Plugin build job URL ending in `/buildWithParameters`. |
| `JENKINS_TRIGGER_USER` | Secret | Existing scoped build service username. |
| `JENKINS_TRIGGER_TOKEN` | Secret | That service's API token. |

The manual producer needs permission to submit the selected job, read its queue
and run, and cancel only its own submission on failure, interruption or timeout.
Do not grant these rights to `JENKINS_AUTH`. A trigger identity scoped only to an
ingress endpoint does not establish permission for this standard job route.
An uncertain submission needs operator reconciliation before retrying.
Manual package publication defaults to false and creates a `build-<full-SHA>`
prerelease without changing the Maven version or publishing to the Jenkins update center.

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

### Repository-owned CI

The repository-owned `.github/workflows/jenkins.yml` declares the check command,
Linux runner resources, local-first execution and archived HPI, checksum and test reports.
Its generic `jenkins-submit.yml` sends metadata only. The controller reads the
exact committed workflow and source. It owns capacity, trusted status reporting
and workspace cleanup. Only a clean local busy result permits overflow.
A started build failure never selects another route.

The lane requests physical runner capacity separately from its workload profile.
`small-web` retains its 4 CPU and 8 GiB workload budget.
Requested capacity does not establish measured plugin demand.
Admission must support this distinction before the lane is enabled.

This route needs an existing approved universal workflow engine and owner policy.
Bind the `HOMELAB_JENKINS_URL` variable and the scoped `JENKINS_TRIGGER_USER`,
`JENKINS_TRIGGER_TOKEN`, `CF_ACCESS_CLIENT_ID` and `CF_ACCESS_CLIENT_SECRET` secrets
after approval for this repository. These are separate from package read credentials.
Same-repository PR heads and default-branch pushes request the `check` lane.
The trusted terminal status is `jenkins/instabox-jenkins-plugin/check`.
Actions submission success does not prove native check success.

Keep the standard Jenkinsfile and package bridge until native adoption is accepted.
The universal workflow is the sole automatic submission producer; package
collection remains separately gated by `JENKINS_PACKAGE_ENABLED`. Release
publication remains a separate manual action and requires explicit approval.

### Optional site integration

The plugin and standard build need no private library or homelab service. Sites
with an existing admission system can enable these integration points separately:

| Binding | Type | Purpose |
| --- | --- | --- |
| `INSTABOX_PLUGIN_CI_LIBRARY` | Jenkins environment | Optional administrator-selected library implementing `checkJenkinsPlugin()`. Replaces the standard Jenkinsfile path. |
| `JENKINS_USE_SITE_ADMISSION` | GitHub variable | Set to `true` for manual read-only observation of the primary check instead of a standard job submission. |

The site service validates repository, branch, commit, and lane against trusted
configuration. It owns resource budgets and result reporting. Its status writer
stays outside application builds and publishes success only after checks and
owned cleanup pass. The collector requires that exact commit status, its native
Jenkins URL, and the same successful build/source proof used by the standard route.
It waits for the primary run without a second submission and never falls back to
a direct job if the primary check fails.

For controllers behind Cloudflare Access, optionally bind the paired GitHub secrets
`CF_ACCESS_CLIENT_ID` and `CF_ACCESS_CLIENT_SECRET`. Other installations leave them unset.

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
