package dev.mcgit.core;

import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for {@link CoordinationService} parts that don't need a live DB:
 * schema contract, unreachable-report behavior, and clean shutdown.
 */
class CoordinationServiceTest {

    private static final McGitLogger QUIET = new McGitLogger() {
        public void debug(String m) { }
        public void info(String m) { }
        public void warn(String m) { }
        public void error(String m) { }
        public void error(String m, Throwable t) { }
    };

    private static CoordinationService service(String url) {
        return new CoordinationService(url, "u", "p", "test-node",
                "servers/test", 1, 30, 900, QUIET,
                () -> "bukkit", () -> "0.0.0-test", () -> null);
    }

    @Test
    void schemaTargetsMcgitNodesWithDbClockTimestamps() {
        assertTrue(CoordinationService.CREATE_NODES_TABLE.contains("mcgit_nodes"));
        // Heartbeat freshness must come from the DB clock, not app time.
        assertFalse(CoordinationService.CREATE_NODES_TABLE.contains("CURRENT_TIMESTAMP"));
    }

    @Test
    void schemaCreatesSelfProvisionedTaskQueue() {
        String ddl = CoordinationService.CREATE_TASKS_TABLE;
        assertTrue(ddl.contains("mcgit_tasks"));
        assertTrue(ddl.contains("AUTO_INCREMENT"));
        assertTrue(ddl.contains("target_node"));
        assertTrue(ddl.contains("status"));
        assertTrue(ddl.contains("expires_at"));
        // Task timestamps must also be DB-clock, never app time.
        assertFalse(ddl.contains("CURRENT_TIMESTAMP"));
    }

    @Test
    void queryOnClosedServiceReportsUnreachableNotException() {
        CoordinationService s = service("jdbc:mysql://127.0.0.1:1/mcgit");
        s.close();
        NetworkReport r = s.queryNodes("local").join();
        assertTrue(r.enabled());
        assertFalse(r.reachable());
        assertEquals("local", r.localNode());
    }

    @Test
    void unreachableDatabaseYieldsUnreachableReport() throws Exception {
        // Port 1 refuses instantly — heartbeat fails, query reports unreachable.
        CoordinationService s = service("jdbc:mysql://127.0.0.1:1/mcgit");
        try {
            s.start();
            NetworkReport r = s.queryNodes("local")
                    .get(15, TimeUnit.SECONDS);
            assertTrue(r.enabled());
            assertFalse(r.reachable());
            assertNotNull(r.error());
        } finally {
            s.close();
        }
    }

    @Test
    void closeIsPromptAndIdempotent() {
        CoordinationService s = service("jdbc:mysql://127.0.0.1:1/mcgit");
        s.start();
        long start = System.nanoTime();
        s.close();
        s.close(); // second close must not throw or hang
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertTrue(elapsedMs < 10_000, "close() took " + elapsedMs + "ms");
    }
}
