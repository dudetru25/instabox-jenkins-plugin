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

Run `bash ci/check.sh` through the approved Jenkins queue and workers.
It requires Python 3.9 or newer and Java 21. It checks the package bridge, then
runs Maven `clean verify` and produces `target/instabox.hpi`.
The Jenkinsfile loads the administrator-selected `INSTABOX_PLUGIN_CI_LIBRARY`
and calls its `checkJenkinsPlugin()` admission entry point. The integration owns
source admission, resource budgets, result reporting, and cleanup.
Keep live API checks opt-in, bounded, and limited to owned synthetic resources.
Keep API credentials out of test fixtures, logs, and artifacts.

Keep commits focused. Include the behavior change and its required regression coverage.
Before public release, select a license and review the complete Git history and release artifacts.

## Packaged builds

The GitHub package workflow supports `main` pushes and manual requests.
Automatic submission is opt-in until the site's admission route and credentials
are configured. A manual request fails explicitly when required bindings are missing.
It submits the version-one request below as the `REQUEST` parameter of an existing
Jenkins admission job. The admission service must validate the repository, branch,
commit, and lane against trusted configuration before scheduling work.

```json
{"version":1,"repository":"https://github.com/OWNER/REPOSITORY.git","branch":"main","sourceSha":"<40-character commit SHA>","lane":"check"}
```

Configure these repository variables and secrets:

| Binding | Type | Value |
| --- | --- | --- |
| `JENKINS_PACKAGE_ENABLED` | Variable | Set to `true` after the admission route and credentials pass acceptance. |
| `JENKINS_ADMISSION_URL` | Variable | HTTPS admission job URL ending in `/buildWithParameters`. |
| `JENKINS_URL` | Variable | HTTPS Jenkins root URL used in native build status links. |
| `JENKINS_STATUS_CONTEXT` | Variable | Exact commit status context written by the trusted Jenkins reporter. |
| `JENKINS_AUTH` | Secret | Dedicated `username:API-token` binding for admission, cancellation, and artifact reads. |
| `CF_ACCESS_CLIENT_ID`, `CF_ACCESS_CLIENT_SECRET` | Secrets | Optional pair when Jenkins is protected by Cloudflare Access service authentication. |

Use a scoped service identity. Do not use controller administrator credentials.
The status writer stays outside application builds. It must publish pending and
terminal states on the exact tested commit, with its native Jenkins build URL.
Publish success only after checks and owned cleanup pass. The workflow accepts
only a matching success status and a successful native build with the same
`SOURCE_SHA` parameter. The job must archive `target/instabox.hpi`.

GitHub Actions performs submission and package transfer only. It does not run Maven
or allocate an alternative build worker. A timed-out or canceled workflow cancels
only its own admission request. An uncertain submission needs operator reconciliation
before retrying. Manual package publication creates a `build-<full-SHA>` prerelease
without changing the Maven version or publishing to the Jenkins update center.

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
