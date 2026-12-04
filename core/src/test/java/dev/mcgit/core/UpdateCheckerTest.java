package dev.mcgit.core;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;

/** Tests for {@link UpdateChecker} version logic and release parsing. */
class UpdateCheckerTest {

    private static final McGitLogger QUIET = new McGitLogger() {
        public void debug(String m) { }
        public void info(String m) { }
        public void warn(String m) { }
        public void error(String m) { }
        public void error(String m, Throwable t) { }
    };

    private UpdateChecker checker(String current) {
        return new UpdateChecker("http://127.0.0.1:1/unused", current, QUIET);
    }

    // ---- version comparison ----

    @Test
    void isNewerComparesDottedVersions() {
        assertTrue(UpdateChecker.isNewer("0.2.10", "0.2.11"));
        assertTrue(UpdateChecker.isNewer("0.2.9", "0.3.0"));
        assertTrue(UpdateChecker.isNewer("0.9.9", "1.0.0"));
        assertFalse(UpdateChecker.isNewer("0.2.11", "0.2.11"));
        assertFalse(UpdateChecker.isNewer("0.2.11", "0.2.10"));
        assertFalse(UpdateChecker.isNewer("0.3.0", "0.2.99"));
        // Different lengths: missing segments count as 0.
        assertTrue(UpdateChecker.isNewer("0.2", "0.2.1"));
        assertFalse(UpdateChecker.isNewer("0.2.1", "0.2"));
    }

    @Test
    void versionParsingToleratesPrefixesAndSuffixes() {
        assertTrue(UpdateChecker.isNewer("0.2.10", "v0.2.11"));
        assertTrue(UpdateChecker.isNewer("0.2.10", "V0.2.11"));
        assertTrue(UpdateChecker.isNewer("0.2.10", "0.2.11-SNAPSHOT"));
        assertTrue(UpdateChecker.isNewer("0.2.10", "0.2.11+build.5"));
        assertFalse(UpdateChecker.isNewer("0.2.11", "v0.2.11"));
        // Garbage never crashes and never counts as newer.
        assertFalse(UpdateChecker.isNewer("0.2.11", "not-a-version"));
        assertFalse(UpdateChecker.isNewer(null, "0.2.11"));
    }

    // ---- release payload parsing ----

    @Test
    void parseReleaseReturnsInfoOnlyWhenNewer() {
        UpdateChecker c = checker("0.2.10");
        String body = """
                {"tag_name":"v0.2.11","html_url":"https://github.com/x/y/releases/tag/v0.2.11"}
                """;
        UpdateChecker.UpdateInfo info = c.parseRelease(body);
        assertNotNull(info);
        assertEquals("v0.2.11", info.tag());
        assertEquals("https://github.com/x/y/releases/tag/v0.2.11", info.url());
        assertTrue(info.describe("0.2.10").contains("newer version"));
        assertTrue(info.describe("0.2.10").contains("0.2.11"));
        assertTrue(info.describe("0.2.10").contains(info.url()));
        assertSame(info, c.latest());
    }

    @Test
    void parseReleaseRejectsSameOrOlderAndBadBodies() {
        UpdateChecker c = checker("0.2.11");
        assertNull(c.parseRelease("{\"tag_name\":\"v0.2.11\",\"html_url\":\"u\"}"));
        assertNull(c.parseRelease("{\"tag_name\":\"v0.2.10\",\"html_url\":\"u\"}"));
        assertNull(c.parseRelease("{\"tag_name\":\"v0.3.0\"}".replace("0.3.0", "0.2.9")));
        assertNull(c.parseRelease("not json at all {{{"));
        assertNull(c.parseRelease("[1,2,3]"));
        assertNull(c.parseRelease("{}"));
        assertNull(c.latest());
    }

    @Test
    void parseReleaseFallsBackToReleasesPageWithoutHtmlUrl() {
        UpdateChecker c = checker("0.2.10");
        UpdateChecker.UpdateInfo info = c.parseRelease("{\"tag_name\":\"v9.9.9\"}");
        assertNotNull(info);
        assertTrue(info.url().contains("releases"));
    }

    // ---- check() never throws and dedupes ----

    @Test
    void checkIsAsyncAndSafeWhenEndpointUnreachable() throws Exception {
        UpdateChecker c = new UpdateChecker("http://127.0.0.1:1/nope", "0.2.11", QUIET);
        try {
            // Completes (with null) rather than throwing or hanging the caller.
            assertNull(c.check().get(15, java.util.concurrent.TimeUnit.SECONDS));
        } finally {
            c.close();
        }
    }

    @Test
    void checkAfterCloseReturnsCompletedFuture() {
        UpdateChecker c = checker("0.2.10");
        c.close();
        // submit() on the dead executor must not throw nor leave inFlight
        // stuck — a later check would otherwise be skipped forever.
        CompletableFuture<UpdateChecker.UpdateInfo> f =
                assertDoesNotThrow(c::check);
        assertTrue(f.isDone());
    }
}
