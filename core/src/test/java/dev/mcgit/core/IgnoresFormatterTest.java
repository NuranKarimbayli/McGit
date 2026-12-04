package dev.mcgit.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Tests for {@link IgnoresFormatter} using the real bundled en_us messages. */
class IgnoresFormatterTest {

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

    @Test
    void uninitializedRepoShowsNoRepoMessage() throws Exception {
        List<String> lines = IgnoresFormatter.lines(IgnoreReport.empty(), null, en());
        assertEquals(1, lines.size());
        assertTrue(lines.get(0).contains("No git repository"), lines.get(0));
    }

    @Test
    void noRulesShowsDedicatedMessage() throws Exception {
        IgnoreReport r = new IgnoreReport(true, false, List.of());
        List<String> lines = IgnoresFormatter.lines(r, null, en());
        assertEquals(1, lines.size());
        assertTrue(lines.get(0).contains("No ignore rules"), lines.get(0));
    }

    @Test
    void rulesButNothingIgnored() throws Exception {
        IgnoreReport r = new IgnoreReport(true, true, List.of());
        List<String> lines = IgnoresFormatter.lines(r, null, en());
        assertTrue(lines.get(0).contains("Nothing is currently ignored"), lines.get(0));
    }

    @Test
    void filterWithNoMatchShowsNotIgnored() throws Exception {
        IgnoreReport r = new IgnoreReport(true, true, List.of());
        List<String> lines = IgnoresFormatter.lines(r, "plugins", en());
        assertTrue(lines.get(0).contains("plugins") && lines.get(0).contains("not ignored"),
                lines.get(0));
    }

    @Test
    void entriesRenderHeaderAndPrunedPaths() throws Exception {
        IgnoreReport r = new IgnoreReport(true, true,
                List.of("logs/", "plugins/x/plugin.jar", "world/"));
        List<String> lines = IgnoresFormatter.lines(r, null, en());
        assertEquals(4, lines.size());
        assertTrue(lines.get(0).contains("Ignored paths") && lines.get(0).contains("3"),
                lines.get(0));
        assertTrue(lines.get(1).contains("logs/"), lines.get(1));
        assertTrue(lines.get(3).contains("world/"), lines.get(3));
    }

    @Test
    void filterHeaderAndTruncation() throws Exception {
        List<String> many = new java.util.ArrayList<>();
        for (int i = 0; i < 25; i++) {
            many.add("dir/file" + i + ".jar");
        }
        IgnoreReport r = new IgnoreReport(true, true, many);
        List<String> lines = IgnoresFormatter.lines(r, "dir", en());
        // header + 20 entries + "… and 5 more"
        assertEquals(22, lines.size());
        assertTrue(lines.get(0).contains("dir"), lines.get(0));
        assertTrue(lines.get(21).contains("5"), lines.get(21));
    }
}
