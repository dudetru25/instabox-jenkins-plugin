#!/usr/bin/env bash
set -euo pipefail

# The InstaBox CI template exposes Java 21 separately from the default Java.
if [[ -n ${JAVA_HOME_21_X64:-} ]]; then
    export JAVA_HOME="$JAVA_HOME_21_X64"
    export PATH="$JAVA_HOME/bin:$PATH"
fi

revision=$(python3 -B ci/source-revision.py)
python3 -B -m unittest discover -s ci -p '*_test.py'
export MAVEN_OPTS="-Xms128m -Xmx768m -XX:MaxMetaspaceSize=384m"
mvn --batch-mode --no-transfer-progress --strict-checksums "-DsourceRevision=$revision" clean verify
python3 -B ci/hpi.py target "$revision" --create
