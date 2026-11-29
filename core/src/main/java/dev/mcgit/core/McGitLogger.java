package dev.mcgit.core;

/**
 * Minimal logging abstraction so the core module has no dependency on any
 * platform's logging facade (java.util.logging, SLF4J, Log4j, etc.).
 * Each platform adapter supplies its own implementation.
 */
public interface McGitLogger {

    void debug(String message);

    void info(String message);

    void warn(String message);

    void error(String message);

    void error(String message, Throwable throwable);
}
