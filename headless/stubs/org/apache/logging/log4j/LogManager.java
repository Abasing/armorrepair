package org.apache.logging.log4j;

/**
 * TEST-RIG STUB - a ~10-line stand-in for log4j-api, used ONLY by the
 * headless test when no real log4j-api jar can be found in the local Gradle
 * caches (CI containers keep theirs in unpredictable homes). The real jar
 * takes precedence whenever run.sh finds one; this stub exists so the test
 * never depends on cache layout.
 *
 * It provides exactly the surface NativeFlow uses: getLogger(String) and
 * info/warn/error/debug(String). Nothing about the flow logic is stubbed -
 * the engine under test is the real, shipped class.
 */
public final class LogManager {

    private LogManager() {
    }

    public static Logger getLogger(String name) {
        return new StubLogger(name);
    }
}
