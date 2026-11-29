package dev.mcgit.velocity;

import dev.mcgit.core.McGitLogger;
import org.slf4j.Logger;

/** Bridges McGit's logger abstraction to the SLF4J logger Velocity injects. */
final class VelocityLogger implements McGitLogger {

    private final Logger logger;

    VelocityLogger(Logger logger) {
        this.logger = logger;
    }

    @Override
    public void debug(String message) {
        logger.debug(message);
    }

    @Override
    public void info(String message) {
        logger.info(message);
    }

    @Override
    public void warn(String message) {
        logger.warn(message);
    }

    @Override
    public void error(String message) {
        logger.error(message);
    }

    @Override
    public void error(String message, Throwable throwable) {
        logger.error(message, throwable);
    }
}
