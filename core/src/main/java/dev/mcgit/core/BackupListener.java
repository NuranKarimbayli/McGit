package dev.mcgit.core;

/**
 * Optional callback for backup progress. All methods may be invoked from any
 * thread (the git worker for git phases, the caller's thread for world
 * saving) — implementations must marshal to their platform's main thread.
 */
public interface BackupListener {

    /** A backup phase began. Called at most once per phase per backup. */
    void onPhase(BackupPhase phase);

    /** A backup run reached a terminal state (success or failure). */
    void onResult(BackupResult result);
}
