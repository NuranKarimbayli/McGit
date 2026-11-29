package dev.mcgit.bungee;

import dev.mcgit.core.McGitLogger;

import java.util.logging.Level;
import java.util.logging.Logger;

/** Bridges McGit's logger abstraction to BungeeCord's java.util.logging. */
final class BungeeLogger implements McGitLogger {

    private final Logger logger;

    BungeeLogger(Logger logger) {
        this.logger = logger;
    }

    @Override
    public void debug(String message) {
        logger.fine(message);
    }

    @Override
    public void info(String message) {
        logger.info(message);
    }

    @Override
    public void warn(String message) {
        logger.warning(message);
    }

    @Override
    public void error(String message) {
        logger.severe(message);
    }

    @Override
    public void error(String message, Throwable throwable) {
        logger.log(Level.SEVERE, message, throwable);
    }
}
