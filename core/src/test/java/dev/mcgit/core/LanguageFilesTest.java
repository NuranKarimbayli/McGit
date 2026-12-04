package dev.mcgit.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Tests for {@link LanguageFiles} — /mcgit lang support. */
class LanguageFilesTest {

    @TempDir
    Path dir;

    private Path languagesDir() throws Exception {
        Path d = dir.resolve("languages");
        Files.createDirectories(d);
        return d;
    }

    // ---- available() ----

    @Test
    void availableListsYmlFilesSorted() throws Exception {
        Path d = languagesDir();
        Files.writeString(d.resolve("tr_tr.yml"), "a: b\n");
        Files.writeString(d.resolve("en_us.yml"), "a: b\n");
        Files.writeString(d.resolve("zz_custom.yml"), "a: b\n");
        Files.writeString(d.resolve("notes.txt"), "not a locale\n");

        assertEquals(List.of("en_us", "tr_tr", "zz_custom"),
                LanguageFiles.available(d));
    }

    @Test
    void availableFallsBackToBundledWhenDirMissing() {
        assertEquals(LanguageManager.bundledLocales(),
                LanguageFiles.available(dir.resolve("nope")));
        assertTrue(LanguageFiles.available(dir.resolve("nope"))
                .contains("en_us"));
    }

    @Test
    void availablePicksUpNewFileWithoutRestart() throws Exception {
        Path d = languagesDir();
        Files.writeString(d.resolve("en_us.yml"), "a: b\n");
        assertFalse(LanguageFiles.available(d).contains("fr_fr"));

        // Simulate a user dropping in a custom locale at runtime.
        Files.writeString(d.resolve("fr_fr.yml"), "a: b\n");
        assertTrue(LanguageFiles.available(d).contains("fr_fr"),
                "tab-completion source must see files added after startup");
    }

    // ---- match() ----

    @Test
    void matchIsCaseAndSeparatorInsensitive() {
        List<String> avail = List.of("en_us", "tr_tr", "es_es");
        assertEquals("tr_tr", LanguageFiles.match("TR_TR", avail));
        assertEquals("tr_tr", LanguageFiles.match("tr-tr", avail));
        assertEquals("en_us", LanguageFiles.match("  EN_us ", avail));
        assertNull(LanguageFiles.match("de_de", avail));
        assertNull(LanguageFiles.match("", avail));
        assertNull(LanguageFiles.match(null, avail));
    }

    // ---- updateLanguage() ----

    @Test
    void updateRewritesExistingKeyPreservingComments() throws Exception {
        Path cfg = dir.resolve("mcgit.yml");
        Files.writeString(cfg, """
                # McGit configuration
                repo:
                  url: "https://example.com/r.git"
                language: en_us # UI language
                git:
                  auto-push: true
                """);

        Path written = LanguageFiles.updateLanguage(cfg, null, "tr_tr");
        assertEquals(cfg, written);

        String text = Files.readString(cfg);
        assertTrue(text.contains("language: \"tr_tr\" # UI language"),
                "value swapped, comment kept: " + text);
        assertTrue(text.contains("auto-push: true"), "other keys untouched");
        assertTrue(text.contains("# McGit configuration"), "header comment kept");
        assertFalse(text.contains("language: en_us"), "old value gone");
    }

    @Test
    void updateAppendsKeyWhenMissing() throws Exception {
        Path cfg = dir.resolve("mcgit.yml");
        Files.writeString(cfg, """
                repo:
                  url: "https://example.com/r.git"
                  branch: "servers/x"
                """);

        LanguageFiles.updateLanguage(cfg, null, "es_es");
        String text = Files.readString(cfg);
        assertTrue(text.contains("language: \"es_es\""), "key appended: " + text);
        assertTrue(text.contains("branch: \"servers/x\""), "nested keys untouched");
        // Appended key must be top-level (column 0).
        assertTrue(text.lines().anyMatch(l -> l.equals("language: \"es_es\"")));
    }

    @Test
    void updatePrefersSecretsLocalWhenItOwnsLanguage() throws Exception {
        Path cfg = dir.resolve("mcgit.yml");
        Path secrets = dir.resolve("secrets.local.yml");
        Files.writeString(cfg, "language: en_us\nrepo:\n  url: x\n");
        Files.writeString(secrets, "# local overrides\nlanguage: ru_ru\n");

        Path written = LanguageFiles.updateLanguage(cfg, secrets, "tr_tr");
        assertEquals(secrets, written, "secrets.local.yml wins the merge");
        assertTrue(Files.readString(secrets).contains("language: \"tr_tr\""));
        assertTrue(Files.readString(cfg).contains("language: en_us"),
                "mcgit.yml must stay untouched — secrets.local.yml overrides it");
    }

    @Test
    void updateFallsBackToMcgitWhenSecretsHasNoLanguage() throws Exception {
        Path cfg = dir.resolve("mcgit.yml");
        Path secrets = dir.resolve("secrets.local.yml");
        Files.writeString(cfg, "language: en_us\n");
        Files.writeString(secrets, "git:\n  token-env-var: CUSTOM\n");

        Path written = LanguageFiles.updateLanguage(cfg, secrets, "es_es");
        assertEquals(cfg, written);
        assertTrue(Files.readString(cfg).contains("language: \"es_es\""));
    }
}
