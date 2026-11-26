# InstaBox for Jenkins

Run Jenkins builds on disposable [InstaBox](https://instabox.sh/) machines.
The plugin creates an agent when a matching build is queued, connects it to
Jenkins, and deletes the owned machine after use. It can supply all build agents
or work alongside existing agents.

```mermaid
flowchart LR
  Repo[Repository Jenkinsfile] --> Queue
  subgraph Controller[Jenkins controller]
    Queue[Jenkins queue] --> Provision
    subgraph Plugin[InstaBox plugin]
      Profiles[Admin profiles] --> Provision[Select profile and check limits]
      Provision --> Launch[Create and connect agent]
      Cleanup[Reconcile and delete owned machine]
    end
  end
  Launch --> API[InstaBox API]
  API --> Box[Disposable machine with one Jenkins executor]
  Queue -->|Assign matching build| Box
  Box --> Results[Jenkins logs and artifacts]
  Box -->|Complete, cancel, or expire| Cleanup
  Cleanup --> API
```

## Install and configure

Requires **Jenkins 2.580.2 or newer** and **Java 21 or newer** on the controller and agents.

1. Download `instabox.hpi` from a packaged build or [release](https://github.com/dudetru25/instabox-jenkins-plugin/releases).
2. Upload it under **Manage Jenkins → Plugins → Advanced settings**.
3. Store your InstaBox API key as a Jenkins **Secret text** credential.
4. Add an **InstaBox** cloud under **Manage Jenkins → Clouds**.
5. Set the HTTPS API origin, credential ID, total agent limit, and machine profiles.

Each profile defines:

| Setting | Purpose |
| --- | --- |
| Name and labels | Select the build lane. Include at least one label unique within the cloud. |
| Template | Provider template ID, optionally pinned as `id@version`. |
| vCPUs and memory | Use an allowed pair, such as 2 and 4096 MiB, or 0 and 0 for provider defaults. |
| Disk growth | Optional size above the included 20 GiB disk, applied before initialization. Zero keeps the included disk. |
| Agent and temporary directories | Dedicated absolute POSIX paths on writable storage. |
| Java and initialization command | Prepare Java 21 or newer and select its executable. Keep credentials out of initialization. |
| Timeouts and limits | Bound provisioning, bootstrap, runtime, and optional per-profile capacity. |

InstaBox determines which templates, sizes, and disk operations your workspace can use.
Profiles match in configured order. The first match owns the request. A full or
blocked profile leaves the build queued. Pending and existing agents count toward
the cloud limit. Separate clouds have separate limits.

## Select agents from a repository

Use normal Jenkins labels in your Jenkinsfile. The labels below are administrator-defined conventions.

```groovy
pipeline {
    agent none
    stages {
        stage('Build') {
            agent { label 'linux-build && instabox' }
            steps {
                checkout scm
                sh './ci/build.sh'
            }
        }
    }
}
```

Create separate profiles for Linux compilation and Android device testing.
Transfer outputs between stages with `stash` or archived artifacts. Each allocation
gets a fresh machine. Mac and iOS builds require a provider template and compatible
agent APIs. They are not verified by this plugin's Linux build checks.

For optional homelab overflow, request `linux-build && (homelab || instabox)`.
Use `linux-build && instabox` for InstaBox only. Jenkins controls scheduling.
Labels select eligible agents. They do not enforce access permissions, provider
priority, or shared CPU and memory budgets.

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

Per-request admission requires a cloud with exactly one profile and explicit CPU
and memory values. That profile supplies launch settings and the CPU, memory and
disk ceilings. Multiple profiles or provider-default sizing are rejected.
For example, a profile with a 200 GiB resize ceiling permits 100 and 200 GiB
requests. The provider still validates allowed CPU/memory pairs and plan limits.
Cloud endpoint, credentials, directories, initialization and runtime limits remain
administrator settings. Requests cannot override them.

The plugin creates from the requested snapshot at the requested CPU/memory size,
without overriding its included disk at creation. It then grows `/data` to the
target before initialization and agent connection. An already-completed resize
is a no-op. A target below the existing size fails without shrinking the disk.

Machines created for admitted workflows use
`instabox-{repo}-{branch}-pr{prNumber}-issue{issueNumber}-{uniqueId}`.
For repository `demo-repo` and branch `issue-45`, an example is
`instabox-demo-repo-issue-45-pr123-issue45-abcdef1234567890`. PR and issue
segments are omitted when unknown. Long names shorten the repository and branch
segments. Trusted admission can also reserve a default-profile agent for an exact
build. It keeps that profile's machine template and size. For a pull request,
the trusted head branch can be supplied separately from the checkout's base branch.
Generic label provisioning keeps UUID names because a build has yet to claim its agent.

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

## Lifecycle and builds

API credentials stay on the controller. The plugin checks the SSH gateway host key
and saves each machine's identity before creation. Retries and controller restarts
retain ownership. Failed cleanup keeps the node for reconciliation. Provider expiry
adds a bound if the controller is lost. Active Pipeline resumption on used agents
is not supported.

The [package workflow](.github/workflows/package.yml) collects the primary Jenkins
check's exact-source HPI as a downloadable artifact. Automatic collection requires
a trusted successful status for the current default-branch head. A manual run
can observe the primary check or explicitly request a standard Jenkins build, and
can also create a prerelease with the HPI and checksum. Configure the bindings in
[CONTRIBUTING.md](CONTRIBUTING.md) before enabling this route. Sites can opt into
read-only observation through a separate configuration flag. The standard job
needs no homelab service.

See [CONTRIBUTING.md](CONTRIBUTING.md) for build commands, migration, and failure handling.
This is an independent project, not an official Jenkins or InstaBox product.
No open-source license has been selected. Select a license before public release.
