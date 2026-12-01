package dev.mcgit.core;

import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** Tests for {@link DebouncedBackup} — settle window, max-wait flush, suppression. */
class DebouncedBackupTest {

    private static final long MIN = TimeUnit.MINUTES.toNanos(1);

    private static long nanos(int minutes) {
        return minutes * MIN;
    }

    @Test
    void cleanWorktreeNeverFires() {
        DebouncedBackup d = new DebouncedBackup(15, 60);
        for (int i = 0; i < 100; i++) {
            assertFalse(d.tick(false, null, nanos(i)));
        }
    }

    @Test
    void firesAfterSignatureSettles() {
        DebouncedBackup d = new DebouncedBackup(15, 60);
        long t = 0;
        // Change appears at t=0; polls every 5 min keep the same signature.
        assertFalse(d.tick(true, "a.yml", t));
        assertFalse(d.tick(true, "a.yml", t + nanos(5)));
        assertFalse(d.tick(true, "a.yml", t + nanos(10)));
        // 15 quiet minutes elapsed → fire.
        assertTrue(d.tick(true, "a.yml", t + nanos(15)));
    }

    @Test
    void signatureChangeResetsQuietWindow() {
        // maxWait=200min so only the settle window can fire in this test.
        DebouncedBackup d = new DebouncedBackup(15, 200);
        long t = 0;
        d.tick(true, "a.yml", t);
        // Keep changing the signature — quiet window keeps resetting.
        for (int i = 1; i <= 20; i++) {
            assertFalse(d.tick(true, "sig" + i, t + i * nanos(5)),
                    "fired early at tick " + i);
        }
        // Now stable for 15 min → fires.
        assertFalse(d.tick(true, "sig20", t + 21 * nanos(5)));
        assertTrue(d.tick(true, "sig20", t + 24 * nanos(5)));
    }

    @Test
    void maxWaitFlushesContinuouslyChangingTree() {
        DebouncedBackup d = new DebouncedBackup(15, 30);
        long t = 0;
        d.tick(true, "s0", t);
        // Signature changes every poll — settle never reached, but at t=30
        // the max-wait flush fires anyway.
        for (int i = 1; i < 6; i++) {
            assertFalse(d.tick(true, "s" + i, t + i * nanos(5)),
                    "fired before max-wait at tick " + i);
        }
        assertTrue(d.tick(true, "s6", t + nanos(30)));
    }

    @Test
    void cleanPeriodResetsEverything() {
        DebouncedBackup d = new DebouncedBackup(15, 60);
        d.tick(true, "a.yml", 0);
        d.tick(true, "a.yml", nanos(10));
        // Goes clean → all timers reset.
        assertFalse(d.tick(false, null, nanos(12)));
        // Dirty again — quiet window restarts from scratch.
        assertFalse(d.tick(true, "a.yml", nanos(13)));
        assertFalse(d.tick(true, "a.yml", nanos(20)));
        assertTrue(d.tick(true, "a.yml", nanos(28)));
    }

    @Test
    void sameSignatureSuppressedAfterFireUntilMaxWait() {
        DebouncedBackup d = new DebouncedBackup(15, 60);
        long t = 0;
        d.tick(true, "a.yml", t);
        assertTrue(d.tick(true, "a.yml", t + nanos(15))); // fired at t=15
        // Backup couldn't commit — same signature keeps coming. Suppressed
        // until 60 min after the fire.
        for (int i = 1; i <= 8; i++) {
            assertFalse(d.tick(true, "a.yml", t + nanos(15) + i * nanos(5)),
                    "refired during suppression at +" + (i * 5) + "min");
        }
        // After maxWait the debounce restarts and fires again after settle.
        long resume = t + nanos(15) + nanos(60);
        assertFalse(d.tick(true, "a.yml", resume));       // observation restarts
        assertFalse(d.tick(true, "a.yml", resume + nanos(10)));
        assertTrue(d.tick(true, "a.yml", resume + nanos(15)));
    }

    @Test
    void changedSignatureBypassesSuppression() {
        DebouncedBackup d = new DebouncedBackup(15, 60);
        long t = 0;
        d.tick(true, "a.yml", t);
        assertTrue(d.tick(true, "a.yml", t + nanos(15)));
        // New changes appear → new debounce cycle, not suppressed.
        assertFalse(d.tick(true, "b.yml", t + nanos(20)));
        assertTrue(d.tick(true, "b.yml", t + nanos(35)));
    }

    @Test
    void zeroSettleFiresOnFirstObservation() {
        DebouncedBackup d = new DebouncedBackup(0, 60);
        // settle=0 → the quiet window is already satisfied on first sight.
        assertTrue(d.tick(true, "a.yml", 0));
    }

    @Test
    void nullSignatureOnlyFlushesViaMaxWait() {
        DebouncedBackup d = new DebouncedBackup(15, 10);
        assertFalse(d.tick(true, null, 0));
        // Signature treated as always-"": quietSince never advances past
        // first observation, so settle never fires — but maxWait does.
        for (int i = 1; i < 2; i++) {
            assertFalse(d.tick(true, null, i * nanos(5)));
        }
        assertTrue(d.tick(true, null, nanos(10)));
    }
}
