package dev.mcgit.core;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * MySQL/MariaDB coordination layer (Phase 1 — read-only node registry).
 *
 * <p>Owns a single daemon thread ({@code mcgit-coord}) that keeps one guarded
 * JDBC {@link Connection}: it upserts this node's row into
 * {@code mcgit_nodes} every {@code heartbeatSeconds} and answers
 * {@link #queryNodes} for {@code /mcgit network}. Heartbeats are
 * <em>self-rescheduling tasks</em> rather than a sleep loop, so status queries
 * always interleave between beats instead of queueing behind a sleeper.
 * All timestamps use the <em>database</em> clock ({@code UNIX_TIMESTAMP()})
 * so application clock skew can never corrupt heartbeat freshness.
 *
 * <p>Failure contract: a dead database never affects git/backup work —
 * connection errors drop the socket, log <b>once</b> per outage, and retry
 * with exponential backoff (1s → 60s cap, rescheduled not slept). Queries
 * during an outage return an unreachable {@link NetworkReport} instead of
 * throwing.
 *
 * <p>Credentials come from {@code network.*} config (already
 * {@code ${ENV_VAR}}-resolved by the loader) and are never logged — error
 * messages are scrubbed of the literal password before logging/reporting.
 */
public final class CoordinationService implements AutoCloseable {

    /** Self-provisioning schema — epoch-second timestamps, DB-clock writes. */
    public static final String CREATE_NODES_TABLE = """
            CREATE TABLE IF NOT EXISTS mcgit_nodes (
              node VARCHAR(64) NOT NULL PRIMARY KEY,
              platform VARCHAR(32) NULL,
              version VARCHAR(32) NULL,
              branch VARCHAR(255) NULL,
              last_heartbeat BIGINT NOT NULL,
              last_backup_status VARCHAR(32) NULL,
              last_backup_at BIGINT NULL,
              first_seen BIGINT NOT NULL,
              updated_at BIGINT NOT NULL
            )""";

    private static final String UPSERT_NODE = """
            INSERT INTO mcgit_nodes
              (node, platform, version, branch, last_heartbeat,
               last_backup_status, last_backup_at, first_seen, updated_at)
            VALUES (?, ?, ?, ?, UNIX_TIMESTAMP(), ?, ?,
                    UNIX_TIMESTAMP(), UNIX_TIMESTAMP())
            ON DUPLICATE KEY UPDATE
              platform = VALUES(platform),
              version = VALUES(version),
              branch = VALUES(branch),
              last_heartbeat = VALUES(last_heartbeat),
              last_backup_status = VALUES(last_backup_status),
              last_backup_at = VALUES(last_backup_at),
              updated_at = VALUES(updated_at)""";

    private static final String SELECT_NODES = """
            SELECT node, platform, version, branch, last_heartbeat,
                   UNIX_TIMESTAMP() AS db_now,
                   last_backup_status, last_backup_at
            FROM mcgit_nodes ORDER BY node""";

    /** This node's last backup outcome as reported to peers (null = none). */
    public record NodeBackupInfo(String status, Long epochSeconds) {
    }

    private static final long INITIAL_BACKOFF_MS = 1_000;
    private static final long MAX_BACKOFF_MS = 60_000;

    private final String jdbcUrl;
    private final String username;
    private final String password;
    private final String nodeName;
    private final String branch;
    private final int heartbeatSeconds;
    private final int staleSeconds;
    private final McGitLogger logger;
    private final Supplier<String> platformSupplier;
    private final Supplier<String> versionSupplier;
    private final Supplier<NodeBackupInfo> backupSupplier;

    private final ScheduledExecutorService exec;
    private volatile Connection conn;
    private volatile boolean closed;
    private volatile boolean schemaReady;
    private volatile boolean outageWarned;
    /** Exponential backoff state — only touched on the coord thread. */
    private long backoffMs = INITIAL_BACKOFF_MS;

    public CoordinationService(String jdbcUrl, String username, String password,
                               String nodeName, String branch,
                               int heartbeatSeconds, int staleSeconds,
                               McGitLogger logger,
                               Supplier<String> platformSupplier,
                               Supplier<String> versionSupplier,
                               Supplier<NodeBackupInfo> backupSupplier) {
        this.jdbcUrl = jdbcUrl;
        this.username = username;
        this.password = password;
        this.nodeName = nodeName;
        this.branch = branch;
        this.heartbeatSeconds = Math.max(1, heartbeatSeconds);
        this.staleSeconds = Math.max(5, staleSeconds);
        this.logger = logger;
        this.platformSupplier = platformSupplier;
        this.versionSupplier = versionSupplier;
        this.backupSupplier = backupSupplier;
        this.exec = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "mcgit-coord");
            t.setDaemon(true);
            return t;
        });
    }

    /** Kicks off the first heartbeat (immediate, then self-reschedules). */
    public void start() {
        scheduleHeartbeat(0);
    }

    private void scheduleHeartbeat(long delayMs) {
        try {
            exec.schedule(this::heartbeatStep, delayMs, TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
            // closed — nothing to schedule
        }
    }

    /**
     * One heartbeat attempt; on success reschedules at the normal cadence,
     * on failure reschedules at the current backoff (which then doubles).
     */
    private void heartbeatStep() {
        if (closed) {
            return;
        }
        try {
            heartbeatOnce();
            if (outageWarned) {
                logger.info("Network coordination database reconnected.");
                outageWarned = false;
            }
            backoffMs = INITIAL_BACKOFF_MS;
            scheduleHeartbeat(heartbeatSeconds * 1000L);
        } catch (Exception e) {
            dropConnection();
            if (!outageWarned) {
                logger.warn("Network coordination database unreachable ("
                        + scrub(e instanceof SQLException se ? se.getMessage()
                                : String.valueOf(e)) + ") — retrying with"
                        + " backoff; /mcgit network will report unreachable");
                outageWarned = true;
            }
            scheduleHeartbeat(nextBackoff());
        }
    }

    private long nextBackoff() {
        long delay = backoffMs;
        backoffMs = Math.min(backoffMs * 2, MAX_BACKOFF_MS);
        return delay;
    }

    /** One schema-check + heartbeat upsert cycle. */
    private void heartbeatOnce() throws SQLException {
        try (Connection c = connection();
             PreparedStatement ps = c.prepareStatement(UPSERT_NODE)) {
            NodeBackupInfo backup = safeBackup();
            ps.setString(1, nodeName);
            ps.setString(2, safe(platformSupplier));
            ps.setString(3, safe(versionSupplier));
            ps.setString(4, branch);
            ps.setString(5, backup != null ? backup.status() : null);
            if (backup != null && backup.epochSeconds() != null) {
                ps.setLong(6, backup.epochSeconds());
            } else {
                ps.setNull(6, java.sql.Types.BIGINT);
            }
            ps.executeUpdate();
        }
    }

    private NodeBackupInfo safeBackup() {
        try {
            return backupSupplier != null ? backupSupplier.get() : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static String safe(Supplier<String> s) {
        try {
            String v = s != null ? s.get() : null;
            return v == null ? null : v;
        } catch (Throwable t) {
            return null;
        }
    }

    // ----------------------------- queries -----------------------------

    /**
     * Read-only node listing for {@code /mcgit network}. Runs on the
     * coordination thread so the single connection stays serialized;
     * completes with an unreachable report (never exceptionally) on DB
     * failure or shutdown.
     */
    public CompletableFuture<NetworkReport> queryNodes(String localNode) {
        if (closed || exec.isShutdown()) {
            return CompletableFuture.completedFuture(
                    NetworkReport.unreachable("service stopped",
                            staleSeconds, localNode));
        }
        CompletableFuture<NetworkReport> f = new CompletableFuture<>();
        try {
            exec.execute(() -> {
                try {
                    f.complete(queryNodesSync(localNode));
                } catch (Throwable t) {
                    f.completeExceptionally(t);
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            return CompletableFuture.completedFuture(
                    NetworkReport.unreachable("service stopped",
                            staleSeconds, localNode));
        }
        return f;
    }

    private NetworkReport queryNodesSync(String localNode) {
        try (Connection c = connection();
             PreparedStatement ps = c.prepareStatement(SELECT_NODES);
             ResultSet rs = ps.executeQuery()) {
            List<NetworkNode> nodes = new ArrayList<>();
            while (rs.next()) {
                long backupAt = rs.getLong(8);
                nodes.add(new NetworkNode(
                        rs.getString(1),
                        rs.getString(2),
                        rs.getString(3),
                        rs.getString(4),
                        rs.getLong(5),
                        rs.getLong(6),
                        rs.getString(7),
                        rs.wasNull() ? null : backupAt));
            }
            return NetworkReport.of(staleSeconds, localNode, nodes);
        } catch (SQLException e) {
            dropConnection();
            return NetworkReport.unreachable(scrub(e.getMessage()),
                    staleSeconds, localNode);
        }
    }

    // --------------------------- connection ----------------------------

    /** Returns the live connection, (re)opening + provisioning if needed. */
    private Connection connection() throws SQLException {
        Connection c = conn;
        if (c == null || c.isClosed()) {
            c = DriverManager.getConnection(jdbcUrl, username, password);
            // Bounded socket timeout so a hung DB can't park the thread;
            // ignored on drivers without setNetworkTimeout support.
            try {
                c.setNetworkTimeout(null, (int) TimeUnit.SECONDS.toMillis(10));
            } catch (SQLException | RuntimeException | AbstractMethodError ignored) {
            }
            conn = c;
            schemaReady = false;
        }
        if (!schemaReady) {
            try (Statement st = c.createStatement()) {
                st.executeUpdate(CREATE_NODES_TABLE);
            }
            schemaReady = true;
        }
        return c;
    }

    private void dropConnection() {
        Connection c = conn;
        conn = null;
        schemaReady = false;
        if (c != null) {
            try {
                c.close();
            } catch (SQLException ignored) {
            }
        }
    }

    @Override
    public void close() {
        closed = true;
        exec.shutdownNow();
        try {
            exec.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        dropConnection();
    }

    // ----------------------------- helpers -----------------------------

    /** Removes the literal password from driver error text before logging. */
    private String scrub(String message) {
        if (message == null) {
            return "unknown";
        }
        String s = message;
        if (password != null && !password.isBlank()) {
            s = s.replace(password, "***");
        }
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 200 ? s.substring(0, 200) + "…" : s;
    }
}
