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

Add the Maven plugin build and Jenkins test harness with the first implementation.
Document exact build and test commands when they exist.
Run project checks through the approved Jenkins queue and workers.
Keep live API checks opt-in, bounded, and limited to owned synthetic resources.
Keep API credentials out of test fixtures, logs, and artifacts.

Keep commits focused. Include the behavior change and its required regression coverage.
Before public release, select a license and review the complete Git history and release artifacts.
