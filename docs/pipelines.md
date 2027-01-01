# Select an agent

Use your [profile labels](setup.md#add-a-profile) to select eligible agents.
Labels do not grant access or set provider priority.

## Jenkinsfile examples

Use `sh` on Linux and `bat` or `powershell` on Windows. This Pipeline from SCM
archives the checked-out commit ID from each machine.

```groovy
node('linux-build && instabox') {
    checkout scm
    sh 'git rev-parse HEAD > linux-revision.txt'
    archiveArtifacts 'linux-revision.txt'
}

node('windows-build && instabox') {
    checkout scm
    bat 'git rev-parse HEAD > windows-revision.txt'
    archiveArtifacts 'windows-revision.txt'
}
```

Each `node` block gets a separate workspace. Use `stash` and `unstash` to transfer
files. Publish test reports and archive outputs inside the block. Use `finally`
to preserve diagnostics if a step fails.

- If your local agents have the `local` label, use `linux-build && (local || instabox)` to allow either pool.
- For macOS or iOS, reserve the dedicated [per-minute Mac profile](setup.md#add-a-profile) by label. Ordinary label demand cannot start a Mac.
- Use Windows agents for headless work. Qualify Android SDK and device support
  before assigning those labels.

## Reserve a machine for one build

Use this only when a trusted Jenkins integration approves requests for specific
builds. The administrator attaches one `InstaboxBuildConfiguration` action to
the exact job, build number and source revision. The shared Pipeline calls
`instaboxAllocate()` without arguments or extra script approvals.

```groovy
timeout(time: 15, unit: 'MINUTES') {
    node(instaboxAllocate()) {
        echo "Allocated ${env.NODE_NAME}"
    }
}
```

Set the timeout to cover queue time and execution. If the reserved agent
fails to connect, the build stops when the timeout expires.

The step waits for capacity without holding an executor. A full cloud creates
no node or provider request. A retry or controller restart uses the same
reservation. Only the admitted build can use it. A used or retiring agent
cannot accept another task.

### Admission requirements

The integration must authorize the repository, deduplicate requests and check
the revision, assigned node and [allocation report](lifecycle.md#check-the-build)
before reporting success.

Pass the approved 40-character lowercase commit SHA as the first string
parameter, using the name bound to the action. If the job defines
`WORKFLOW_CONFIGURATION`, pass its exact trusted default as the second string
parameter. Extra or reordered parameters fail validation.

- **Profile reservation.** Use `InstaboxBuildConfiguration.reserveProfile` with
  a label expression to keep the profile's template and size. The job's
  `WORKFLOW_CONFIGURATION` JSON must include `repository` (`owner/repo`),
  `branch` and the matching `sourceSha`.
- **Snapshot request.** Supply the map below to `InstaboxBuildConfiguration`.
  The administrator retains control of credentials, directories, initialization
  and runtime limits.

Jenkins sets `INSTABOX_MACHINE_RESERVED=true` for a profile reservation or
`INSTABOX_MACHINE_CONFIGURED=true` for a snapshot request. These variables
identify the request type. Check the allocation report for the result.

With valid workflow metadata, the machine name includes the repository, branch
and a unique suffix. The plugin uses `pullRequestHeadBranch` when present and
keeps the optional `pullRequest` number and branch issue number when shortening names. Ordinary label
requests use UUIDs.

### Per-request machine configuration

The map must contain exactly these five fields. All values except `snapshotId`
are integers.

| Field | Allowed value |
| --- | --- |
| `schemaVersion` | `1` |
| `snapshotId` | A pinned snapshot ID, `sn_` followed by 26 lowercase letters or digits |
| `vcpus` | 1–32 |
| `memoryMiB` | 1024–65536 |
| `diskGiB` | 20–1024 |

Use a cloud with exactly one profile and explicit CPU and memory limits.
Requests must fit that profile and the provider plan. The disk ceiling is
20 GiB unless the profile sets a larger size.

The plugin creates the machine from the snapshot, then grows `/data` before
initialization. It skips a resize if the size already matches. A smaller
target fails without shrinking the disk.
