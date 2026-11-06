# InstaBox Jenkins Plugin

A Jenkins cloud plugin project for disposable build agents on [InstaBox](https://instabox.sh/).

The intended integration uses Jenkins's queue and agent lifecycle, with the InstaBox API handling machine creation and deletion.
Jenkins remains responsible for build execution, logs, artifacts, and results.

## Scope

- Provision agents when configured build capacity is occupied.
- Preserve provisioning identity across retries and controller restarts.
- Delete owned machines after completion, cancellation, or failed startup.
- Configure credentials, capacity, and machine templates through Jenkins.

The plugin provisions one executor per disposable machine for its configured label.
Each node persists its provisioning identity before creation. It saves the returned
machine and operation IDs, then waits for creation to finish before preparing the agent.
Repeated launches reconcile the same operation and reuse the provider idempotency key. The machine is deleted after
its first build, an idle interval, startup failure, or its configured runtime limit.
Cleanup errors retain the Jenkins node and retry; they do not silently discard ownership.

Configure an HTTPS API origin, a Jenkins secret-text credential ID, one label,
a versioned template, machine limits, and an agent directory under `/data`.
The initialization command must prepare Java 21 or newer. It runs as the provider's
machine user and must not contain credentials. The SSH gateway host key is checked
against the fingerprint returned by the authenticated API. The API also selects
the gateway hostname; it can differ from the API origin. Agent JVM and build
temporary files use the dedicated agent directory on `/data`, preserving Jenkins
disk monitoring when the provider supplies a small `/tmp` filesystem.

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

This initial implementation requires Jenkins 2.580.2 and Java 21. It does not migrate
existing agents or choose a local-versus-cloud build policy for other projects.

## Development

Read [CONTRIBUTING.md](CONTRIBUTING.md) before making changes.
This is an independent project, not an official Jenkins or InstaBox product.
No open-source license has been selected. Select a license before public release.
