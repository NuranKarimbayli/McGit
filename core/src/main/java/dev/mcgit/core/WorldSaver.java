package dev.mcgit.core;

/**
 * Implemented by platform adapters to flush world data to disk before a
 * backup's git phase begins. Called synchronously on the thread that invoked
 * {@link McGitCore#backupNow()} — adapters should call backupNow() from their
 * main thread so saves happen safely.
 *
 * <p>Proxy platforms (Velocity/BungeeCord) own no worlds and should leave
 * this unset (null) — the git phase then runs entirely async.
 */
@FunctionalInterface
public interface WorldSaver {

    /**
     * Persist all world/player data. Implementations should perform the
     * equivalent of {@code save-all flush} before returning.
     */
    void saveAll() throws Exception;
}
