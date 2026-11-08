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

## Lifecycle and builds

API credentials stay on the controller. The plugin checks the SSH gateway host key
and saves each machine's identity before creation. Retries and controller restarts
retain ownership. Failed cleanup keeps the node for reconciliation. Provider expiry
adds a bound if the controller is lost. Active Pipeline resumption on used agents
is not supported.

The [package workflow](.github/workflows/package.yml) submits builds to a standard
Jenkins job. Jenkins builds and checks the HPI. No homelab service is required.
The workflow collects successful packages as downloadable artifacts. A manual run
can also create a prerelease with the HPI and checksum. Configure the bindings in
[CONTRIBUTING.md](CONTRIBUTING.md) before enabling this route. Sites can opt into
their existing admission service through a separate configuration flag.

See [CONTRIBUTING.md](CONTRIBUTING.md) for build commands, migration, and failure handling.
This is an independent project, not an official Jenkins or InstaBox product.
No open-source license has been selected. Select a license before public release.
