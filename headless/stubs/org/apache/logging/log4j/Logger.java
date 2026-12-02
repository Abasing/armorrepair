package org.apache.logging.log4j;

/**
 * TEST-RIG STUB - a stand-in interface for log4j-api's Logger, used ONLY by
 * the headless test when no real log4j-api jar can be found in the local
 * Gradle caches (CI containers keep theirs in unpredictable homes). It must
 * be an INTERFACE because the compiled engine classes issue
 * invokeinterface calls against log4j's interface - a class here fails with
 * IncompatibleClassChangeError.
 *
 * It provides exactly the surface NativeFlow uses. Nothing about the flow
 * logic is stubbed - the engine under test is the real, shipped class.
 */
public interface Logger {

    void info(String message);

    void warn(String message);

    void error(String message);

    void debug(String message);
}
