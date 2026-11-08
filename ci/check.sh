#!/usr/bin/env bash
set -euo pipefail
python3 -B -m unittest discover -s ci -p '*_test.py'
export MAVEN_OPTS="-Xms128m -Xmx768m -XX:MaxMetaspaceSize=384m"
mvn --batch-mode --no-transfer-progress --strict-checksums clean verify
