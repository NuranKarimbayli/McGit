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
 * <p>Phase 2 adds a durable task queue ({@code mcgit_tasks}): nodes enqueue
 * typed tasks (currently {@code BACKUP}) targeted at a registry node, and
 * each node's coord thread claims its pending work with an atomic
 * {@code UPDATE … WHERE status='pending'} after every successful heartbeat.
 * Claimed tasks are handed to a {@link TaskRunner} (supplied by
 * {@code McGitCore}, which marshals onto the platform thread so Bukkit's
 * world-save runs safely) and the outcome is written back to the row.
 * Stale claims are reclaimed after {@value #STALE_CLAIM_SECONDS}s and
 * pending tasks expire after the configured TTL instead of executing
 * hours later.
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

    /** Self-provisioning task queue — epoch-second timestamps, DB-clock. */
    public static final String CREATE_TASKS_TABLE = """
            CREATE TABLE IF NOT EXISTS mcgit_tasks (
              id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
              target_node VARCHAR(64) NOT NULL,
              type VARCHAR(32) NOT NULL,
              paths TEXT NULL,
              message VARCHAR(512) NULL,
              status VARCHAR(16) NOT NULL,
              result VARCHAR(64) NULL,
              detail VARCHAR(255) NULL,
              created_by VARCHAR(64) NULL,
              attempts INT NOT NULL DEFAULT 0,
              created_at BIGINT NOT NULL,
              claimed_at BIGINT NULL,
              finished_at BIGINT NULL,
              expires_at BIGINT NULL,
              INDEX idx_claim (target_node, status, expires_at)
            )""";

    /** Task type executed by every Phase 2 node: run a backup now. */
    public static final String TASK_BACKUP = "BACKUP";

    /** A claimed task handed to the platform-side runner. */
    public record NetworkTask(long id, String type, String paths,
                              String message) {
    }

    /** Completion channel back into the queue (any thread). */
    public interface TaskCompletion {
        /** Terminal write-back: {@code ok} → done, else failed. */
        void finish(boolean ok, String result, String detail);

        /** Transient failure (e.g. node busy) — back to pending. */
        void requeue();
    }

    /** Executes a claimed task; MUST marshal onto the platform thread. */
    @FunctionalInterface
    public interface TaskRunner {
        void run(NetworkTask task, TaskCompletion done);
    }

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
    /** A 'claimed' row older than this is assumed crashed → requeue/fail. */
    private static final long STALE_CLAIM_SECONDS = 600;
    /** Max claim attempts before a repeatedly-crashing task fails. */
    private static final int MAX_TASK_ATTEMPTS = 10;
    /** Max pending+claimed tasks per node — queue-flood guard. */
    private static final int MAX_PENDING_PER_NODE = 8;
    /** Default task TTL when {@code network.task-ttl-seconds} is unset. */
    private static final int DEFAULT_TASK_TTL_SECONDS = 900;

    private static final String SELECT_TASK_TARGETS_ALL = """
            SELECT node FROM mcgit_nodes ORDER BY node""";

    private static final String SELECT_TASK_TARGET = """
            SELECT node FROM mcgit_nodes WHERE node = ?""";

    private static final String COUNT_PENDING_TASKS = """
            SELECT COUNT(*) FROM mcgit_tasks
            WHERE target_node = ? AND status IN ('pending','claimed')""";

    private static final String INSERT_TASK = """
            INSERT INTO mcgit_tasks
              (target_node, type, paths, message, status, created_by,
               created_at, expires_at)
            VALUES (?, ?, ?, ?, 'pending', ?, UNIX_TIMESTAMP(),
                    UNIX_TIMESTAMP() + ?)""";

    private static final String EXPIRE_TASKS = """
            UPDATE mcgit_tasks SET status = 'expired',
                   finished_at = UNIX_TIMESTAMP()
            WHERE status = 'pending' AND expires_at IS NOT NULL
              AND expires_at <= UNIX_TIMESTAMP()""";

    private static final String RECLAIM_STALE_CLAIMS = """
            UPDATE mcgit_tasks SET
              status = CASE WHEN attempts >= %d THEN 'failed' ELSE 'pending' END,
              result = CASE WHEN attempts >= %d THEN 'stale' ELSE result END,
              detail = CASE WHEN attempts >= %d
                            THEN 'claim timed out' ELSE detail END,
              finished_at = CASE WHEN attempts >= %d
                                 THEN UNIX_TIMESTAMP() ELSE finished_at END,
              claimed_at = NULL
            WHERE status = 'claimed'
              AND claimed_at < UNIX_TIMESTAMP() - %d""";

    private static final String SELECT_NEXT_TASK = """
            SELECT id, type, paths, message FROM mcgit_tasks
            WHERE target_node = ? AND status = 'pending'
              AND (expires_at IS NULL OR expires_at > UNIX_TIMESTAMP())
            ORDER BY id LIMIT 1""";

    private static final String CLAIM_TASK = """
            UPDATE mcgit_tasks SET status = 'claimed',
                   claimed_at = UNIX_TIMESTAMP(), attempts = attempts + 1
            WHERE id = ? AND status = 'pending'""";

    private static final String FINISH_TASK = """
            UPDATE mcgit_tasks SET status = ?, result = ?, detail = ?,
                   finished_at = UNIX_TIMESTAMP()
            WHERE id = ?""";

    private static final String REQUEUE_TASK = """
            UPDATE mcgit_tasks SET status = 'pending', claimed_at = NULL
            WHERE id = ? AND status = 'claimed'""";

    private final String jdbcUrl;
    private final String username;
    private final String password;
    private final String nodeName;
    private final String branch;
    private final int heartbeatSeconds;
    private final int staleSeconds;
    private final int taskTtlSeconds;
    private final McGitLogger logger;
    private final Supplier<String> platformSupplier;
    private final Supplier<String> versionSupplier;
    private final Supplier<NodeBackupInfo> backupSupplier;

    private final ScheduledExecutorService exec;
    private volatile Connection conn;
    private volatile boolean closed;
    private volatile boolean schemaReady;
    private volatile boolean outageWarned;
    private volatile TaskRunner taskRunner;
    /** Exponential backoff state — only touched on the coord thread. */
    private long backoffMs = INITIAL_BACKOFF_MS;

    public CoordinationService(String jdbcUrl, String username, String password,
                               String nodeName, String branch,
                               int heartbeatSeconds, int staleSeconds,
                               int taskTtlSeconds,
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
        this.taskTtlSeconds = taskTtlSeconds > 0
                ? taskTtlSeconds : DEFAULT_TASK_TTL_SECONDS;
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
            pollTasks();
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

    /** Sets the executor for claimed tasks — call before {@link #start()}. */
    public void setTaskRunner(TaskRunner runner) {
        this.taskRunner = runner;
    }

    // ----------------------------- tasks -------------------------------

    /**
     * Enqueues {@code BACKUP} tasks. {@code targetNode} is a registry node
     * name or {@code "*"} for every registered node. Returns per-node
     * outcomes; never throws — DB failure yields an unreachable report.
     */
    public CompletableFuture<NetworkDispatchReport> dispatchBackup(
            String targetNode, String paths, String message,
            String createdBy, String localNode) {
        if (closed || exec.isShutdown()) {
            return CompletableFuture.completedFuture(
                    NetworkDispatchReport.unreachable("service stopped",
                            localNode));
        }
        CompletableFuture<NetworkDispatchReport> f = new CompletableFuture<>();
        try {
            exec.execute(() -> {
                try {
                    f.complete(dispatchBackupSync(targetNode, paths, message,
                            createdBy, localNode));
                } catch (Throwable t) {
                    f.completeExceptionally(t);
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            return CompletableFuture.completedFuture(
                    NetworkDispatchReport.unreachable("service stopped",
                            localNode));
        }
        return f;
    }

    private NetworkDispatchReport dispatchBackupSync(String targetNode,
            String paths, String message, String createdBy,
            String localNode) {
        try (Connection c = connection()) {
            List<String> targets = new ArrayList<>();
            if ("*".equals(targetNode)) {
                try (PreparedStatement ps = c.prepareStatement(
                        SELECT_TASK_TARGETS_ALL);
                     ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        targets.add(rs.getString(1));
                    }
                }
            } else {
                try (PreparedStatement ps = c.prepareStatement(
                        SELECT_TASK_TARGET)) {
                    ps.setString(1, targetNode);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            targets.add(rs.getString(1));
                        }
                    }
                }
                if (targets.isEmpty()) {
                    return NetworkDispatchReport.of(localNode,
                            List.of(new NetworkDispatchReport.Entry(
                                    targetNode, false, "unknown node")));
                }
            }
            if (targets.isEmpty()) {
                return NetworkDispatchReport.of(localNode, List.of());
            }
            List<NetworkDispatchReport.Entry> entries = new ArrayList<>();
            for (String node : targets) {
                entries.add(enqueueOne(c, node, paths, message, createdBy));
            }
            return NetworkDispatchReport.of(localNode, entries);
        } catch (SQLException e) {
            dropConnection();
            return NetworkDispatchReport.unreachable(scrub(e.getMessage()),
                    localNode);
        }
    }

    private NetworkDispatchReport.Entry enqueueOne(Connection c,
            String node, String paths, String message, String createdBy)
            throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(COUNT_PENDING_TASKS)) {
            ps.setString(1, node);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next() && rs.getInt(1) >= MAX_PENDING_PER_NODE) {
                    return new NetworkDispatchReport.Entry(node, false,
                            "queue full");
                }
            }
        }
        long id;
        try (PreparedStatement ps = c.prepareStatement(INSERT_TASK,
                java.sql.Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, node);
            ps.setString(2, TASK_BACKUP);
            ps.setString(3, paths);
            ps.setString(4, message);
            ps.setString(5, createdBy);
            ps.setInt(6, taskTtlSeconds);
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                id = keys.next() ? keys.getLong(1) : -1;
            }
        }
        return new NetworkDispatchReport.Entry(node, true,
                "queued #" + id);
    }

    /**
     * Housekeeping + claim one pending task for this node. Runs on the
     * coord thread right after a successful heartbeat; a failure here
     * propagates into {@link #heartbeatStep}'s outage handling.
     */
    private void pollTasks() throws SQLException {
        try (Connection c = connection();
             Statement st = c.createStatement()) {
            st.executeUpdate(EXPIRE_TASKS);
            st.executeUpdate(String.format(RECLAIM_STALE_CLAIMS,
                    MAX_TASK_ATTEMPTS, MAX_TASK_ATTEMPTS, MAX_TASK_ATTEMPTS,
                    MAX_TASK_ATTEMPTS, STALE_CLAIM_SECONDS));
        }
        claimNext();
    }

    private void claimNext() throws SQLException {
        TaskRunner runner = taskRunner;
        if (runner == null) {
            return;
        }
        NetworkTask task = null;
        try (Connection c = connection();
             PreparedStatement sel = c.prepareStatement(SELECT_NEXT_TASK);
             PreparedStatement claim = c.prepareStatement(CLAIM_TASK)) {
            sel.setString(1, nodeName);
            try (ResultSet rs = sel.executeQuery()) {
                if (rs.next()) {
                    task = new NetworkTask(rs.getLong(1), rs.getString(2),
                            rs.getString(3), rs.getString(4));
                }
            }
            if (task == null) {
                return;
            }
            // Atomic claim — a racing claimant loses the UPDATE and skips.
            claim.setLong(1, task.id());
            if (claim.executeUpdate() != 1) {
                return;
            }
        }
        final NetworkTask claimed = task;
        if (!TASK_BACKUP.equals(claimed.type())) {
            finishTask(claimed.id(), false, "UNSUPPORTED", "unknown type");
            return;
        }
        TaskCompletion done = new TaskCompletion() {
            @Override
            public void finish(boolean ok, String result, String detail) {
                finishTask(claimed.id(), ok, result, detail);
            }

            @Override
            public void requeue() {
                requeueTask(claimed.id());
            }
        };
        try {
            runner.run(claimed, done);
        } catch (Throwable t) {
            finishTask(claimed.id(), false, "FAILED",
                    scrub(String.valueOf(t)));
        }
    }

    /** Writes a terminal task outcome; runs on the coord thread. */
    private void finishTask(long id, boolean ok, String result,
                            String detail) {
        try {
            exec.execute(() -> {
                try (Connection c = connection();
                     PreparedStatement ps = c.prepareStatement(FINISH_TASK)) {
                    ps.setString(1, ok ? "done" : "failed");
                    ps.setString(2, result == null ? null
                            : result.substring(0, Math.min(64, result.length())));
                    String d = detail == null ? null : scrub(detail);
                    ps.setString(3, d == null ? null
                            : d.substring(0, Math.min(255, d.length())));
                    ps.setLong(4, id);
                    ps.executeUpdate();
                } catch (SQLException e) {
                    dropConnection();
                } catch (java.util.concurrent.RejectedExecutionException e) {
                    // closed — row stays 'claimed' until stale-claim sweep
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
        }
    }

    /** Returns a claimed task to pending (transient failure, e.g. busy). */
    private void requeueTask(long id) {
        try {
            exec.execute(() -> {
                try (Connection c = connection();
                     PreparedStatement ps = c.prepareStatement(REQUEUE_TASK)) {
                    ps.setLong(1, id);
                    ps.executeUpdate();
                } catch (SQLException e) {
                    dropConnection();
                } catch (java.util.concurrent.RejectedExecutionException e) {
                    // closed
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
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
                st.executeUpdate(CREATE_TASKS_TABLE);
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
