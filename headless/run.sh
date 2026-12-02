#!/bin/bash
# Headless live test: runs the REAL exe-flow engine (the NativeFlow class
# from build/classes/main - the exact code that ships in the jar) end to end
# against the SimGame vanilla-mechanics simulator, through every scenario
# including the v3 hover-drift regression and the fault-injection rollbacks.
#
# Requirements: `gradle build` ran first (build/classes/main must exist) and
# a JDK 8 (JDK8=... overrides the default path).
#
# log4j: the engine logs through log4j-api. When a real jar can be found in
# the local Gradle caches it is used; otherwise a minimal stub
# (headless/stubs) is compiled in so the test never depends on cache layout
# (CI containers keep their Gradle homes in unpredictable places).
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

# staleness guard: run.sh does NOT rebuild the engine, so fail loudly when a
# source file is newer than the compiled classes (otherwise the test would
# silently verify stale code)
NEWEST_SRC=$(find src/main/java -name '*.java' -newer "$CLASSES/net/zaminmc/armorrepair/helper/NativeFlow.class" -print -quit 2>/dev/null || true)
if [ -n "$NEWEST_SRC" ]; then
    echo "build/classes/main is STALE: $NEWEST_SRC is newer - run 'gradle build' first" >&2
    exit 2
fi

OUT=build/headless-classes
rm -rf "$OUT"
mkdir -p "$OUT/stubs"

echo "== compiling the log4j test stub (shadowed by any real jar) =="
"$JDK8/bin/javac" -encoding UTF-8 -d "$OUT/stubs" \
    headless/stubs/org/apache/logging/log4j/LogManager.java \
    headless/stubs/org/apache/logging/log4j/Logger.java \
    headless/stubs/org/apache/logging/log4j/StubLogger.java

# prefer a real log4j-api when one is findable; the stub is the fallback
# (HEADLESS_FORCE_LOG4J_STUB=1 forces the fallback, e.g. to test CI parity)
LOG4J=""
if [ "${HEADLESS_FORCE_LOG4J_STUB:-0}" != "1" ]; then
    for root in "${GRADLE_USER_HOME:-}" "$HOME/.gradle" /root/.gradle \
                /github/home/.gradle ../gradle-home \
                /home/z/my-project/armorrepair/gradle-home; do
        [ -z "$root" ] && continue
        hit=$(find "$root" -name 'log4j-api-*.jar' ! -name '*sources*' 2>/dev/null | head -1 || true)
        if [ -n "$hit" ]; then LOG4J="$hit"; break; fi
    done
fi
if [ -n "$LOG4J" ]; then
    echo "log4j: real jar at $LOG4J"
    LOG4J_CP="$LOG4J"
else
    echo "log4j: no jar found - using the test stub"
    LOG4J_CP=""
fi

# classpath order matters: classes, then the real jar (if any), then the stub
CP="$CLASSES${LOG4J_CP:+:$LOG4J_CP}:$OUT/stubs"

echo "== compiling the simulator =="
"$JDK8/bin/javac" -encoding UTF-8 -cp "$CP" \
    -d "$OUT" headless/WinPump.java headless/SimGame.java headless/SimLink.java headless/HeadlessTest.java

echo "== running the headless live test =="
"$JDK8/bin/java" -cp "$CP:$OUT" net.zaminmc.armorrepair.helper.HeadlessTest
