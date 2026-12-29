# Agent lifecycle and recovery

[View the architecture diagram](architecture.png)

## How a build runs

| Step | What happens | Implementation |
| --- | --- | --- |
| Queue | Jenkins requests capacity for a label expression. | [Cloud](../src/main/java/io/jenkins/plugins/instabox/InstaboxCloud.java#L94) |
| Match | The first matching profile owns the request. A full or blocked profile leaves it queued. | [Profile selection](../src/main/java/io/jenkins/plugins/instabox/InstaboxCloud.java#L86) |
| Create | Jenkins saves the node identity and request before calling InstaBox. It records the machine and operation IDs from the reply. | [Provisioning](../src/main/java/io/jenkins/plugins/instabox/InstaboxAgent.java#L224) |
| Start | The plugin waits for readiness, prepares the machine, verifies the SSH host key and starts Jenkins Remoting. The API key stays on the controller. | [Launcher](../src/main/java/io/jenkins/plugins/instabox/InstaboxLauncher.java#L35) |
| Retire | The agent stops accepting work after one task. The plugin checks ownership and verifies deletion before releasing the slot. | [Retention](../src/main/java/io/jenkins/plugins/instabox/InstaboxRetention.java#L79) · [Cleanup](../src/main/java/io/jenkins/plugins/instabox/InstaboxAgent.java#L468) |

Each cloud counts pending and registered agents, including those waiting for
cleanup. [Reserved builds](pipelines.md#reserve-a-machine-for-one-build) share
the same limits. Canceling a reservation also retires an unused node.
A cancellation before the provisioning deadline leaves the profile available,
even if the provider replies after the deadline.

The plugin retires agents that exceed the runtime limit, disconnect after
accepting work or stay online and idle for more than a minute.

## Check the build

Find **InstaBox** on the build page. Expand **Machine and operations** to
inspect the IDs when available. The Jenkins run API exposes an [`InstaboxRunAction`](../src/main/java/io/jenkins/plugins/instabox/InstaboxRunAction.java#L86)
for each allocation, including the node, admitted SHA when present, diagnostics,
task completion, build result and cleanup state.

| Cleanup | Meaning |
| --- | --- |
| `PENDING` | Jenkins still needs proof. An unresolved node keeps its slot. |
| `DELETED` | The matching delete operation succeeded and the machine is absent. |
| `NOT_CREATED` | Jenkins confirmed that no machine was created. |

The build result stays unset until the run finishes. The allocation succeeds
only with `SUCCESS`, a completed task, all three provider IDs, no diagnostic
and `DELETED`. A stopped machine or a missing lookup alone is insufficient.

## Recover from a failure

- **Build stays queued.** Check labels, profile order, agent limits and cloud
  diagnostics. Provider rejections delay retries for one minute. After a
  capacity or rate limit, the same agent retries until its provisioning
  timeout. A failed, timed-out or truncated preparation command blocks the
  profile. Fix the command and save the cloud. These diagnostics clear on
  controller restart.
- **Controller restarts.** Jenkins can retry an uncertain create with the saved
  request and idempotency key. It cannot resume work on a used agent.
  Keep the job name and folder stable so the saved report still matches the run.
- **Cleanup stays pending.** Verify the machine and operation IDs with
  InstaBox before removing any ownership record. Never delete by name alone.
  Provider expiry limits the machine lifetime but cannot prove deletion.
  Reconcile unresolved creates manually after the seven-day idempotency window.
