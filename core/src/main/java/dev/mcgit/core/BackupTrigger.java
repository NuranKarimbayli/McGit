package dev.mcgit.core;

/** What initiated a backup run — surfaced to listeners (Discord, logs). */
public enum BackupTrigger {
    /** Player/console ran {@code /mcgit backup}. */
    MANUAL,
    /** Scheduled auto-backup interval elapsed. */
    AUTO,
    /** Final backup during plugin shutdown ({@code backup-on-shutdown}). */
    SHUTDOWN,
    /** Backup dispatched remotely via the network task queue (Phase 2). */
    REMOTE
}
