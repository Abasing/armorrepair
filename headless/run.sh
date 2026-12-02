#!/bin/bash
# Headless live test: runs the REAL exe-flow engine (the NativeFlow class
# from build/classes/main - the exact code that ships in the jar) end to end
# against the SimGame vanilla-mechanics simulator, through every scenario
# including the v3 hover-drift regression and the fault-injection rollbacks.
#
# Requirements: `gradle build` ran first (build/classes/main must exist) and
# a JDK 8 (JDK8=... overrides the default path). The log4j-api jar is found
# in the local Gradle caches; any copy works.
#
# Exit 0 = all checks passed.

set -euo pipefail
cd "$(dirname "$0")/.."

JDK8="${JDK8:-/home/z/my-project/tools/jdk8}"
if [ ! -x "$JDK8/bin/javac" ]; then
    JDK8="$(dirname "$(dirname "$(readlink -f "$(which javac)")")")"
fi
echo "JDK: $JDK8 ($("$JDK8/bin/javac" -version 2>&1))"

CLASSES=build/classes/main
if [ ! -f "$CLASSES/net/zaminmc/armorrepair/helper/NativeFlow.class" ]; then
    echo "build/classes/main is missing - run 'gradle build' first" >&2
    exit 2
fi

LOG4J=""
for root in "${GRADLE_USER_HOME:-}" "$HOME/.gradle" ../gradle-home /home/z/my-project/armorrepair/gradle-home; do
    [ -z "$root" ] && continue
    hit=$(find "$root" -name 'log4j-api-*.jar' ! -name '*sources*' 2>/dev/null | head -1 || true)
    if [ -n "$hit" ]; then LOG4J="$hit"; break; fi
done
if [ -z "$LOG4J" ]; then
    echo "log4j-api jar not found in the Gradle caches" >&2
    exit 2
fi
echo "log4j: $LOG4J"

CP="$CLASSES:$LOG4J"
OUT=build/headless-classes
rm -rf "$OUT"
mkdir -p "$OUT"

echo "== compiling the simulator =="
"$JDK8/bin/javac" -encoding UTF-8 -Xlint:deprecation -cp "$CP" \
    -d "$OUT" headless/SimGame.java headless/SimLink.java headless/HeadlessTest.java

echo "== running the headless live test =="
"$JDK8/bin/java" -cp "$CP:$OUT" net.zaminmc.armorrepair.helper.HeadlessTest
