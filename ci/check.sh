#!/usr/bin/env bash
set -euo pipefail
export MAVEN_OPTS="-Xms128m -Xmx768m -XX:MaxMetaspaceSize=384m"
mvn --batch-mode --no-transfer-progress --strict-checksums clean verify
