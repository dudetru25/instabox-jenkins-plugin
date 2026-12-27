#!/usr/bin/env bash
set -euo pipefail

# The InstaBox CI template exposes Java 21 separately from the default Java.
if [[ -n ${JAVA_HOME_21_X64:-} ]]; then
    export JAVA_HOME="$JAVA_HOME_21_X64"
    export PATH="$JAVA_HOME/bin:$PATH"
fi

python3 -B -m unittest discover -s ci -p '*_test.py'
export MAVEN_OPTS="-Xms128m -Xmx768m -XX:MaxMetaspaceSize=384m"
revision=$(python3 -B ci/source-revision.py)
mvn --batch-mode --no-transfer-progress --strict-checksums "-DsourceRevision=$revision" clean verify
python3 -B - "$revision" <<'PY'
import hashlib
import importlib.util
from pathlib import Path
import sys

spec = importlib.util.spec_from_file_location('bridge', 'ci/jenkins-package.py')
bridge = importlib.util.module_from_spec(spec)
spec.loader.exec_module(bridge)
package = Path('target/instabox.hpi')
bridge.validate_hpi(package.read_bytes(), sys.argv[1])
Path('target/instabox.hpi.sha256').write_text(hashlib.sha256(package.read_bytes()).hexdigest()
                                           + '  instabox.hpi\n', encoding='ascii')
PY
