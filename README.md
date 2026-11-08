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
A rejected first create request can release its node. A rejected retry after an
uncertain response retains the original ownership record, including after a
controller restart. Cleanup must reconcile that original request before removal.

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

## Per-request machine configuration

The repo CI action passes one machine configuration through trusted Jenkins
admission. Admission attaches an `InstaboxBuildConfiguration` action bound to the
exact job, build number and source revision. The shared Pipeline uses
`node(instaboxAllocate())` when that action is present. The native step needs no
script approvals and waits for cloud capacity without holding a build executor.
No additional cloud profile is required for each CPU, memory or storage combination.

The administrator-only `InstaboxCloud.provisionConfiguredAgent(requestId, configuration)`
method remains available for trusted integrations. Repository Pipelines use the
native step, which takes its settings from the admitted build action rather than
Pipeline arguments or build parameters.

The configuration is a map with exactly these fields:

| Field | Type | Meaning |
| --- | --- | --- |
| `schemaVersion` | Integer | `1` |
| `snapshotId` | String | Pinned provider snapshot ID |
| `vcpus` | Integer | Requested machine CPU count |
| `memoryMiB` | Integer | Requested machine memory in MiB |
| `diskGiB` | Integer | Target persistent disk size in GiB |

The reusable repo CI workflow accepts this map as its JSON `machine` input. Its
version-2 request contains both the machine map and exact source SHA. The site's
admission adapter owns repository authorization, request deduplication, and the
saved reporter contract. It verifies the actual build action and allocated node
before reporting success. The plugin does not parse project recipes or receive
provider credentials from repo workflows. Plugin installation alone does not
upgrade an existing action or ingress contract. Legacy requests retain their
configured-label path.

The cloud's CPU, memory and larger configured disk size bound new requests.
For example, a cloud with a 200 GiB resize ceiling permits 100 and 200 GiB
requests. The provider still validates allowed CPU/memory pairs and plan limits.
Cloud endpoint, credentials, directories, initialization and runtime limits remain
administrator settings. Requests cannot override them.

The plugin creates from the requested snapshot at the requested CPU/memory size,
without overriding its included disk at creation. It then grows `/data` to the
target before initialization and agent connection. An already-completed resize
is a no-op. A target below the existing size fails without shrinking the disk.

The durable admission request ID selects the same node and provider idempotency
key across retries. The saved node retains its original configuration across
controller restarts. A conflicting configuration, used node, or retiring node is
rejected. Configured nodes use only their unique node label, so unrelated builds
cannot select them through the cloud's general label. All allocations share the
cloud agent limit. A full cloud throws `CapacityUnavailableException` for admission
to defer. It creates no node or provider request for that attempt.

The Pipeline step retries that capacity condition and resumes after controller
restart with the same build identity. Cancellation and build completion retire
only that build's owned allocation, including a node that never received a task.
A copied action cannot authorize another build or a different source revision.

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

## Integration boundary

The plugin owns provider credentials, machine identity, creation, disk growth,
agent connection, retention, and owned-machine deletion through Jenkins lifecycle APIs.
Site integrations request configured labels through Jenkins. They must not create
or delete the same machines through a separate orchestration path.

Shared CI owns request admission, duplicate build prevention, local resource
reservations, project recipes, runtime installation, artifact collection, workspace
cleanup, and trusted commit reporting. These controls apply across worker providers.
Deleting an agent does not prove that application resources or external workloads
have completed cleanup. Keep that proof with the owning CI or deployment integration.

## Development

Read [CONTRIBUTING.md](CONTRIBUTING.md) before making changes.
This is an independent project, not an official Jenkins or InstaBox product.
No open-source license has been selected. Select a license before public release.
