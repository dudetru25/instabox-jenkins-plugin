# InstaBox for Jenkins

Run a Jenkins task on a disposable [InstaBox](https://instabox.sh/) machine
with Linux, Windows Server 2025 or a reserved macOS worker. Each agent has one executor. The plugin
keeps the API key on the controller and verifies deletion before releasing
the agent slot.

[Set up a cloud](docs/setup.md) · [Pipeline examples](docs/pipelines.md) · [Recovery](docs/lifecycle.md#recover-from-a-failure) · [Build and test](CONTRIBUTING.md#checks)

[![Jenkins matches a queued task to a profile, creates an InstaBox machine and connects over SSH. Jenkins retains the build record and archived files after cleanup.](docs/architecture.png)](docs/architecture.png)

1. **Match.** Jenkins requests an agent for a label expression. The first
   matching profile sets the machine size and launch settings. If the
   profile is full, the task stays queued.
2. **Create.** The plugin saves the request before calling the machine API.
   If the reply is lost, Jenkins can retry with the same identity.
3. **Run.** Jenkins connects over SSH and runs one task. When the task ends,
   the plugin deletes the machine and checks that it is gone.

## Run your first build

Use Jenkins 2.580.2 or later and Java 21 or later on the controller and agents.

1. [Install the plugin and add a cloud](docs/setup.md#add-the-cloud).
   Store the API key as a **Secret text** credential with **System** scope.
2. [Add a Linux profile](docs/setup.md#add-a-profile) with the labels
   `linux-build instabox`. Use a template with Java on `PATH`.
3. Run this scripted Pipeline in Jenkins.

```groovy
node('linux-build && instabox') {
    sh 'java --version > java-version.txt 2>&1'
    archiveArtifacts artifacts: 'java-version.txt'
}
```

Open the build page and download `java-version.txt` from **Build Artifacts**.
Archive files inside the `node` block because the workspace disappears with
the machine.

## Check cleanup

Open **InstaBox** on the build page. The build result and [machine cleanup](docs/lifecycle.md)
are separate. A successful build can still have cleanup pending.

| Status | What it means |
| --- | --- |
| `DELETED` | The delete operation succeeded and the machine is absent. |
| `NOT_CREATED` | Jenkins confirmed that no machine was created. |
| `PENDING` | Jenkins still needs confirmation. An unresolved agent keeps its slot. |

If cleanup stays pending, [check the machine and operation IDs](docs/lifecycle.md#recover-from-a-failure)
before removing any ownership record.

This independent plugin is available under the [MIT License](LICENSE).
