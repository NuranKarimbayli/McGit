package dev.mcgit.core;

/**
 * Platform-agnostic state machine for debounced auto-backup.
 *
 * <p>Adapters poll {@link #tick(boolean, String, long)} on their own scheduler
 * (typically every {@code debounce-check-minutes}) with a dirty flag and a
 * cheap change signature. A backup fires when either:
 * <ul>
 *   <li>the signature has been unchanged for {@code settleNanos} — the
 *       worktree "settled" after the last detected change, or</li>
 *   <li>{@code maxWaitNanos} elapsed since the dirty period began — the
 *       safety flush that guarantees continuously-changing trees still get
 *       backed up.</li>
 * </ul>
 *
 * <p>After firing, the same signature is suppressed until {@code maxWait}
 * elapses again — this prevents a hot loop when a backup cannot commit
 * (e.g. a permanently locked file) while still allowing retries.
 *
 * <p>Not thread-safe: adapters call {@link #tick} from a single scheduler
 * context (the git thread's future callback in practice).
 */
public final class DebouncedBackup {

    private final long settleNanos;
    private final long maxWaitNanos;

    /** Start of the current continuous dirty period (-1 = clean/idle). */
    private long dirtySince = -1;
    /** Last time the change signature differed from the previous tick. */
    private long quietSince = -1;
    private String signature;

    /** Signature of the most recent fired backup + when it fired. */
    private String firedSignature;
    private long firedNanos = -1;

    public DebouncedBackup(int settleMinutes, int maxWaitMinutes) {
        this.settleNanos = minutesToNanos(settleMinutes);
        // maxWait <= 0 means "no safety flush" (shouldn't happen in practice —
        // interval=0 disables auto-backup entirely before this is reached).
        this.maxWaitNanos = maxWaitMinutes > 0 ? minutesToNanos(maxWaitMinutes) : Long.MAX_VALUE;
    }

    private static long minutesToNanos(int minutes) {
        return java.util.concurrent.TimeUnit.MINUTES.toNanos(Math.max(0, minutes));
    }

    /**
     * One poll tick.
     *
     * @param dirty     whether the worktree has uncommitted changes
     * @param signature stable identifier of the current change set (e.g. sorted
     *                  changed paths); ignored when {@code dirty} is false
     * @param nowNanos  {@link System#nanoTime()} at poll time
     * @return {@code true} when a backup should fire now
     */
    public boolean tick(boolean dirty, String signature, long nowNanos) {
        if (!dirty) {
            reset();
            return false;
        }
        if (signature == null) {
            // Caller couldn't compute a signature — treat as always-changing
            // so only the max-wait flush can fire.
            signature = "";
        }

        // Suppression window: same signature as the last fired backup and
        // maxWait hasn't elapsed since — don't retry yet.
        if (signature.equals(firedSignature) && firedNanos >= 0
                && nowNanos - firedNanos < maxWaitNanos) {
            return false;
        }

        if (dirtySince < 0) {
            dirtySince = nowNanos;
        }
        if (!signature.equals(this.signature)) {
            this.signature = signature;
            quietSince = nowNanos;
        }

        boolean settled = nowNanos - quietSince >= settleNanos;
        boolean flushed = nowNanos - dirtySince >= maxWaitNanos;
        if (!settled && !flushed) {
            return false;
        }

        firedSignature = signature;
        firedNanos = nowNanos;
        // Restart observation so the post-backup clean tree (or a changed
        // signature) starts a fresh debounce window.
        this.signature = null;
        dirtySince = -1;
        quietSince = -1;
        return true;
    }

    /** Clears all state — call on config reload or manual state resets. */
    public void reset() {
        dirtySince = -1;
        quietSince = -1;
        signature = null;
        firedSignature = null;
        firedNanos = -1;
    }
}
