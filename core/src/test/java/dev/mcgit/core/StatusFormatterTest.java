package dev.mcgit.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/** Tests for {@link StatusFormatter} using the real bundled en_us messages. */
class StatusFormatterTest {

    @TempDir
    Path dataDir;

    private static final McGitLogger QUIET = new McGitLogger() {
        public void debug(String m) { }
        public void info(String m) { }
        public void warn(String m) { }
        public void error(String m) { }
        public void error(String m, Throwable t) { }
    };

    private Messages en() throws java.io.IOException {
        LanguageManager lm = new LanguageManager(dataDir);
        lm.ensureDefaults(QUIET);
        return lm.load("en_us", QUIET);
    }

    private static RepoInfo info(Integer unpushed, Long lastPush, Long gitBytes) {
        return new RepoInfo(true, "servers/prod", "abcdef1234567890", "baseline",
                true, false, unpushed, lastPush, gitBytes);
    }

    @Test
    void uninitializedRepoShowsNoRepoMessage() throws Exception {
        String out = StatusFormatter.lines(RepoInfo.empty(), en());
        assertTrue(out.contains("No git repository"), out);
    }

    @Test
    void fullStatusShowsAllFields() throws Exception {
        long fiveMinAgo = System.currentTimeMillis() - 5 * 60_000;
        String out = StatusFormatter.lines(info(2, fiveMinAgo, 1536L), en());
        assertTrue(out.contains("servers/prod"), out);
        assertTrue(out.contains("abcdef1"), out);
        assertTrue(out.contains("Unpushed commits") && out.contains("2"), out);
        assertTrue(out.contains("5m ago (") , out);
        assertTrue(out.contains("Repository (.git) size"), out);
    }

    @Test
    void missingUpstreamShowsIndicatorNotZero() throws Exception {
        String out = StatusFormatter.lines(info(null, null, 100L), en());
        assertTrue(out.contains("no upstream"), out);
        assertFalse(out.contains("Unpushed commits: &f0")
                || out.contains("Unpushed commits: 0"), out);
        assertTrue(out.contains("Last push") && out.contains("never"), out);
    }

    @Test
    void detachedHeadRendersBranchPlaceholder() throws Exception {
        RepoInfo detached = new RepoInfo(true, null, "abc123", "msg",
                false, true, null, null, null);
        String out = StatusFormatter.lines(detached, en());
        assertTrue(out.contains("(none)"), out);
        assertTrue(out.contains("uncommitted changes"), out);
    }

    @Test
    void formatPushTimeBuckets() {
        long now = System.currentTimeMillis();
        assertTrue(StatusFormatter.formatPushTime(now - 30_000).startsWith("30s ago ("));
        assertTrue(StatusFormatter.formatPushTime(now - 5 * 60_000).startsWith("5m ago ("));
        assertTrue(StatusFormatter.formatPushTime(now - 3 * 3600_000).startsWith("3h ago ("));
        assertTrue(StatusFormatter.formatPushTime(now - 2 * 86400_000L).startsWith("2d ago ("));
        // Absolute part looks like "yyyy-MM-dd HH:mm".
        assertTrue(StatusFormatter.formatPushTime(now).matches(".*\\(\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}\\)"));
        // Future timestamps clamp instead of going negative.
        assertTrue(StatusFormatter.formatPushTime(now + 60_000).startsWith("0s ago ("));
    }
}
