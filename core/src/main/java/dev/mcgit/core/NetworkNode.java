package dev.mcgit.core;

/**
 * One row of the {@code mcgit_nodes} registry as seen by
 * {@code /mcgit network}: a McGit node's identity plus its heartbeat and
 * last reported backup outcome.
 *
 * <p>All timestamps are unix epoch <em>seconds</em>. {@code dbNowEpoch} is
 * the database's own clock ({@code UNIX_TIMESTAMP()}), so heartbeat age is
 * computed DB-side vs DB-side and application clock skew can never mark a
 * healthy node offline.
 *
 * @param node                registry name (config or branch-derived)
 * @param platform            adapter platform id (bukkit/velocity/bungee)
 * @param version             plugin version reported by the node
 * @param branch              the node's configured backup branch
 * @param lastHeartbeatEpoch  unix seconds of the last heartbeat upsert
 * @param dbNowEpoch          unix seconds from {@code UNIX_TIMESTAMP()}
 * @param lastBackupStatus    last backup outcome name, or null
 * @param lastBackupAtEpoch   unix seconds of that backup, or null
 */
public record NetworkNode(String node, String platform, String version,
                          String branch, long lastHeartbeatEpoch,
                          long dbNowEpoch, String lastBackupStatus,
                          Long lastBackupAtEpoch) {

    /** Seconds since the last heartbeat, clamped at 0 (DB clock vs DB clock). */
    public long heartbeatAgeSeconds() {
        return Math.max(0, dbNowEpoch - lastHeartbeatEpoch);
    }

    /** Online = heartbeat fresher than the configured stale threshold. */
    public boolean isOnline(long staleSeconds) {
        return heartbeatAgeSeconds() <= staleSeconds;
    }
}
