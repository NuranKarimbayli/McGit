package dev.mcgit.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/** Tests for {@link LanguageManager} — extraction, loading, fallback. */
class LanguageManagerTest {

    @TempDir
    Path dataDir;

    private static final McGitLogger QUIET = new McGitLogger() {
        public void debug(String m) { }
        public void info(String m) { }
        public void warn(String m) { }
        public void error(String m) { }
        public void error(String m, Throwable t) { }
    };

    private LanguageManager manager() {
        return new LanguageManager(dataDir);
    }

    // ---- extraction ----

    @Test
    void ensureDefaultsExtractsBundledLanguages() throws Exception {
        LanguageManager lm = manager();
        lm.ensureDefaults(QUIET);

        Path en = lm.dir().resolve("en_us.yml");
        Path ru = lm.dir().resolve("ru_ru.yml");
        Path tr = lm.dir().resolve("tr_tr.yml");
        Path es = lm.dir().resolve("es_es.yml");
        assertTrue(Files.isRegularFile(en));
        assertTrue(Files.isRegularFile(ru));
        assertTrue(Files.isRegularFile(tr));
        assertTrue(Files.isRegularFile(es));
        String enText = Files.readString(en);
        assertTrue(enText.contains("command.not-running"));
        assertTrue(enText.contains("update.available"));
        assertTrue(Files.readString(ru).contains("command.not-running"));
        assertTrue(Files.readString(tr).contains("command.not-running"));
        assertTrue(Files.readString(es).contains("command.not-running"));
    }

    @Test
    void ensureDefaultsNeverOverwritesUserEdits() throws Exception {
        LanguageManager lm = manager();
        lm.ensureDefaults(QUIET);
        Path en = lm.dir().resolve("en_us.yml");
        Files.writeString(en, "# my custom edit\ncommand.not-running: CUSTOM\n");

        lm.ensureDefaults(QUIET); // second run must not clobber
        assertEquals("# my custom edit\ncommand.not-running: CUSTOM\n",
                Files.readString(en));
    }

    // ---- loading & fallback ----

    @Test
    void loadsBundledEnglishWithoutAnyFiles() {
        // No ensureDefaults — bundled resource alone must satisfy lookups.
        Messages m = manager().load("en_us", QUIET);
        assertEquals("&cMcGit is not running.", m.t("command.not-running"));
        assertTrue(m.t("update.available", "latest", "v9.9.9", "current", "v1",
                "url", "https://x").contains("v9.9.9"));
    }

    @Test
    void loadsRussianLocale() throws Exception {
        LanguageManager lm = manager();
        lm.ensureDefaults(QUIET);
        Messages m = lm.load("ru_ru", QUIET);
        assertEquals("&cMcGit не запущен.", m.t("command.not-running"));
        // ru_ru covers every bundled key — nothing falls back unexpectedly.
        assertTrue(m.t("result.failed", "detail", "x").contains("не удалось"));
    }

    @Test
    void loadsTurkishLocale() throws Exception {
        LanguageManager lm = manager();
        lm.ensureDefaults(QUIET);
        Messages m = lm.load("tr_tr", QUIET);
        assertEquals("&cMcGit çalışmıyor.", m.t("command.not-running"));
        // tr_tr covers every bundled key — placeholders substitute cleanly.
        String msg = m.t("result.failed", "detail", "disk full");
        assertTrue(msg.contains("başarısız"));
        assertTrue(msg.contains("disk full"));
    }

    @Test
    void loadsSpanishLocale() throws Exception {
        LanguageManager lm = manager();
        lm.ensureDefaults(QUIET);
        Messages m = lm.load("es_es", QUIET);
        assertEquals("&cMcGit no se está ejecutando.", m.t("command.not-running"));
        // es_es covers every bundled key — placeholders substitute cleanly.
        String msg = m.t("result.failed", "detail", "disk full");
        assertTrue(msg.contains("copia de seguridad"));
        assertTrue(msg.contains("disk full"));
    }

    @Test
    void customLocaleFileIsUsedAndMissingKeysFallBack() throws Exception {
        LanguageManager lm = manager();
        lm.ensureDefaults(QUIET);
        // tr_tr.yml overrides one key, omits everything else.
        Files.writeString(lm.dir().resolve("tr_tr.yml"),
                "command.not-running: \"TR: kapali\"\n");

        Messages m = lm.load("tr_tr", QUIET);
        assertEquals("TR: kapali", m.t("command.not-running"));
        // Missing key → en_us value, never null/raw key.
        assertEquals("&cUnknown command &f'bogus'&c. Type &e/mcgit help&c for the command list.",
                m.t("command.unknown-subcommand", "sub", "bogus"));
    }

    @Test
    void missingLocaleFileFallsBackToEnglish() {
        Messages m = manager().load("de_de", QUIET);
        assertEquals("&cMcGit is not running.", m.t("command.not-running"));
        assertEquals("&aMcGit reloaded.", m.t("command.reloaded"));
    }

    @Test
    void unknownKeyReturnsKeyNotNull() {
        Messages m = manager().load("en_us", QUIET);
        assertEquals("some.unknown.key", m.t("some.unknown.key"));
    }

    @Test
    void placeholderSubstitution() {
        Messages m = Messages.of(Map.of("k", "Hi {name}, branch {branch}!"));
        assertEquals("Hi Nura, branch main!",
                m.t("k", "name", "Nura", "branch", "main"));
    }

    @Test
    void sanitizeRejectsPathTraversal() {
        assertEquals("en_us", LanguageManager.sanitize(null));
        assertEquals("en_us", LanguageManager.sanitize("../etc/passwd"));
        assertEquals("tr_tr", LanguageManager.sanitize("TR_TR"));
        assertEquals("az_az", LanguageManager.sanitize("az-az"));
        assertEquals("en_us", LanguageManager.sanitize("a".repeat(40)));
    }

    @Test
    void malformedCustomFileIsIgnoredNotFatal() throws Exception {
        LanguageManager lm = manager();
        lm.ensureDefaults(QUIET);
        Files.writeString(lm.dir().resolve("bad_xx.yml"), "key: [unclosed\n");
        Messages m = lm.load("bad_xx", QUIET);
        // Falls back to en_us entirely.
        assertEquals("&cMcGit is not running.", m.t("command.not-running"));
    }

    @Test
    void localeNamesAreCaseInsensitiveFiles() throws Exception {
        LanguageManager lm = manager();
        lm.ensureDefaults(QUIET);
        // ru_ru.yml exists; asking for RU_RU still finds ru_ru.yml? No —
        // sanitize lowercases but file lookup uses the sanitized name,
        // and ru_ru.yml exists on disk → works.
        Messages m = lm.load("RU_RU", QUIET);
        assertEquals("&cMcGit не запущен.", m.t("command.not-running"));
    }
}
