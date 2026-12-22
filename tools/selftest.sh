#!/bin/bash
# JVM self-tests of Hodegos (no Android, no phone, no dash). They end with ALL PASS.
set -euo pipefail
cd "$(dirname "$0")/.."
OUT=$(mktemp -d "${XDG_RUNTIME_DIR:-/tmp}/hodegos-selftest.XXXX"); trap '[ -n "${KEEP:-}" ] || rm -rf "$OUT"' EXIT
MAIN=dev.hodegos.SelfTest
MORE=$(find app/src/btools app/third_party -name '*.java')
# every source folder that has no Android in it, plus the tests
javac --release 17 -nowarn -d "$OUT/classes" app/src/dev/hodegos/{proto,nav,theme,weather,notify,report,geo,route}/*.java $MORE app/test/dev/hodegos/*.java
java -cp "$OUT/classes" $MAIN "$@"
