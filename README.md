# InstaBox for Jenkins

Run Jenkins builds on disposable [InstaBox](https://instabox.sh/) machines with
Linux or Windows Server 2025. Each agent runs one task. Jenkins verifies
deletion before releasing the agent slot.

[Setup](docs/setup.md) · [Pipelines](docs/pipelines.md) · [Agent lifecycle](docs/lifecycle.md) · [Build and test](CONTRIBUTING.md#checks)

[![Jenkins matches a queued Pipeline to a profile, starts one InstaBox agent and records the build result and cleanup status.](docs/architecture.png)](docs/architecture.png)

## Try a Linux agent

Use Jenkins 2.580.2+ with Java 21+ on the controller and agents.
[Configure a Linux profile](docs/setup.md#add-a-profile), then use its labels in your Jenkinsfile.

```groovy
node('linux-build && instabox') {
    sh 'java --version'
}
```

Archive any files you need before leaving the `node` block.

This independent plugin has no open-source license yet.
