# InstaBox Jenkins Plugin

A Jenkins cloud plugin project for disposable build agents on [InstaBox](https://instabox.sh/).

The intended integration uses Jenkins's queue and agent lifecycle, with the InstaBox API handling machine creation and deletion.
Jenkins remains responsible for build execution, logs, artifacts, and results.

## Scope

- Provision agents when configured build capacity is occupied.
- Preserve provisioning identity across retries and controller restarts.
- Delete owned machines after completion, cancellation, or failed startup.
- Configure credentials, capacity, and machine templates through Jenkins.

This repository contains the project foundation. It has no plugin implementation or build configuration yet.

## Development

Read [CONTRIBUTING.md](CONTRIBUTING.md) before making changes.
This is an independent project, not an official Jenkins or InstaBox product.
No open-source license has been selected. Select a license before public release.
