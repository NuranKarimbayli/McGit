package dev.mcgit.bukkit;

import static org.junit.jupiter.api.Assertions.assertFalse;

import org.junit.jupiter.api.Test;

/**
 * Verifies {@link Sync}'s platform probes degrade safely when no Minecraft
 * server is running (unit-test JVM, paper-api on the classpath but no
 * CraftServer). On a real Folia jar {@code isFolia()} flips true — that path
 * is covered by the live smoke test, not here.
 */
class SyncTest {

    @Test
    void probesDoNotThrowWithoutServer() {
        // paper-api is present but Bukkit.getServer() is uninitialized —
        // every probe must catch and report the classic fallback.
        assertFalse(Sync.modern());
        assertFalse(Sync.isFolia());
    }
}
