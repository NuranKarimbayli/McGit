package dev.mcgit.core;

/**
 * Outcome of a backup attempt. Adapters map this to user-facing messages.
 */
public final class BackupResult {

    public enum Status {
        /** Commit created and (if enabled) pushed successfully. */
        SUCCESS,
        /** Working tree had no changes worth committing. */
        NOTHING_TO_COMMIT,
        /** Commit succeeded but push was rejected (e.g. non-fast-forward, auth failure). */
        PUSH_REJECTED,
        /** Another backup is already running. */
        ALREADY_RUNNING,
        /** Core is shut down or not started. */
        SHUTTING_DOWN,
        /** Unexpected failure; see {@link #detail()}. */
        FAILED
    }

    private final Status status;
    private final String detail;
    private final String commitId;
    private final boolean pushed;

    private BackupResult(Status status, String detail, String commitId, boolean pushed) {
        this.status = status;
        this.detail = detail;
        this.commitId = commitId;
        this.pushed = pushed;
    }

    public static BackupResult of(Status status) {
        return new BackupResult(status, null, null, false);
    }

    public static BackupResult of(Status status, String detail) {
        return new BackupResult(status, detail, null, false);
    }

    public static BackupResult success(String commitId, boolean pushed) {
        return new BackupResult(Status.SUCCESS, null, commitId, pushed);
    }

    public Status status() { return status; }
    public String detail() { return detail; }
    public String commitId() { return commitId; }
    public boolean pushed() { return pushed; }

    @Override
    public String toString() {
        return "BackupResult{" + status + (detail != null ? ", detail='" + detail + '\'' : "")
                + (commitId != null ? ", commit=" + commitId : "") + ", pushed=" + pushed + '}';
    }
}
