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

The GitHub package workflow supports `main` pushes and manual requests. By default,
it calls the standard Jenkins job with `SOURCE_SHA`. Configure these bindings:

| Binding | Type | Value |
| --- | --- | --- |
| `JENKINS_PACKAGE_ENABLED` | Variable | Set to `true` after the Jenkins job and credentials pass acceptance. |
| `JENKINS_URL` | Variable | HTTPS Jenkins root URL. |
| `JENKINS_JOB_URL` | Variable | Plugin build job URL ending in `/buildWithParameters`. |
| `JENKINS_AUTH` | Secret | Scoped `username:API-token` for building, cancellation, and artifact reads. |

Use a scoped service identity. Do not use controller administrator credentials.
The workflow accepts only a successful native Jenkins run with the same `SOURCE_SHA`
parameter and an archived `target/instabox.hpi` whose manifest `Implementation-Build`
equals that SHA. Missing bindings fail explicitly
on a manual run. Automatic submission stays off until enabled.

GitHub Actions performs submission and package transfer only. It does not run Maven
or allocate an alternative build worker. A timed-out or canceled workflow cancels
only its own submitted job. An uncertain submission needs operator reconciliation
before retrying. Manual package publication creates a `build-<full-SHA>` prerelease
without changing the Maven version or publishing to the Jenkins update center.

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
Automatic package submission remains separately gated by `JENKINS_PACKAGE_ENABLED`.
Do not enable both producers for the same update. Release publication remains a
separate manual action and requires explicit approval.

### Optional site admission

The plugin and standard build need no private library or homelab service. Sites
with an existing admission system can enable these integration points separately:

| Binding | Type | Purpose |
| --- | --- | --- |
| `INSTABOX_PLUGIN_CI_LIBRARY` | Jenkins environment | Optional administrator-selected library implementing `checkJenkinsPlugin()`. Replaces the standard Jenkinsfile path. |
| `JENKINS_USE_SITE_ADMISSION` | GitHub variable | Set to `true` to submit through the site service instead of `JENKINS_JOB_URL`. |
| `JENKINS_ADMISSION_URL` | GitHub variable | Site admission job URL ending in `/buildWithParameters`. |
| `JENKINS_STATUS_CONTEXT` | GitHub variable | Exact commit status context written by the trusted site reporter. |

The optional site adapter sends this version-one JSON as the job's `REQUEST` parameter:

```json
{"version":1,"repository":"https://github.com/OWNER/REPOSITORY.git","branch":"main","sourceSha":"<40-character commit SHA>","lane":"check"}
```

The site service validates repository, branch, commit, and lane against trusted
configuration. It owns resource budgets and result reporting. Its status writer
stays outside application builds and publishes success only after checks and
owned cleanup pass. The adapter requires that exact commit status, its native
Jenkins URL, and the same successful build/source proof used by the standard route.
It does not fall back to a direct job if admission fails.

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
