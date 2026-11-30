package dev.mcgit.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/** Tests for {@link DiscordConfigLoader} — defaults, parsing, fallbacks. */
class DiscordConfigLoaderTest {

    @TempDir
    Path dir;

    private Path write(String yaml) throws Exception {
        Path f = dir.resolve("discord.yml");
        Files.writeString(f, yaml);
        return f;
    }

    @Test
    void missingFileGeneratesCommentedDefault() throws Exception {
        Path f = dir.resolve("discord.yml");
        DiscordConfig cfg = DiscordConfigLoader.loadOrCreate(f);

        assertTrue(Files.exists(f));
        String text = Files.readString(f);
        assertTrue(text.contains("enabled: false"));
        assertTrue(text.contains("webhook-url"));
        assertTrue(text.contains("notify-on-success"));
        assertTrue(text.contains("fields:"));

        // Defaults: disabled until configured, sensible toggles.
        assertFalse(cfg.enabled);
        assertEquals("", cfg.webhookUrl);
        assertEquals("McGit", cfg.username);
        assertTrue(cfg.notifyOnSuccess);
        assertTrue(cfg.notifyOnFailure);
        assertFalse(cfg.notifyOnNoChanges);
        assertTrue(cfg.notifyOnShutdownBackup);
        assertEquals("", cfg.failureMention);
        assertNotNull(cfg.success);
        assertNotNull(cfg.failure);
        assertNotNull(cfg.noChanges);
        assertFalse(cfg.success.fields().isEmpty());
    }

    @Test
    void customValuesAreParsed() throws Exception {
        DiscordConfig cfg = DiscordConfigLoader.loadOrCreate(write("""
                enabled: true
                webhook-url: "https://discord.com/api/webhooks/1/abc"
                username: "BackupBot"
                avatar-url: "https://example.com/a.png"
                notify-on-success: false
                notify-on-no-changes: true
                notify-on-shutdown-backup: false
                failure-mention: "<@&123>"
                success:
                  title: "Done {server}"
                  description: "{files-changed} files"
                  color: "#FF0000"
                  thumbnail-url: "https://example.com/t.png"
                  footer-text: "foot {branch}"
                  footer-icon-url: "https://example.com/f.png"
                  timestamp: false
                  fields:
                    - name: "A"
                      value: "B"
                      inline: true
                """));

        assertTrue(cfg.enabled);
        assertEquals("https://discord.com/api/webhooks/1/abc", cfg.webhookUrl);
        assertEquals("BackupBot", cfg.username);
        assertEquals("https://example.com/a.png", cfg.avatarUrl);
        assertFalse(cfg.notifyOnSuccess);
        assertTrue(cfg.notifyOnNoChanges);
        assertFalse(cfg.notifyOnShutdownBackup);
        assertEquals("<@&123>", cfg.failureMention);

        DiscordConfig.Embed s = cfg.success;
        assertEquals("Done {server}", s.title());
        assertEquals("{files-changed} files", s.description());
        assertEquals(0xFF0000, s.color());
        assertEquals("https://example.com/t.png", s.thumbnailUrl());
        assertEquals("foot {branch}", s.footerText());
        assertEquals("https://example.com/f.png", s.footerIconUrl());
        assertFalse(s.timestamp());
        assertEquals(1, s.fields().size());
        assertEquals("A", s.fields().get(0).name());
        assertEquals("B", s.fields().get(0).value());
        assertTrue(s.fields().get(0).inline());

        // Unspecified embeds keep builder defaults.
        assertNotNull(cfg.failure);
        assertNotNull(cfg.noChanges);
    }

    @Test
    void colorParsingVariants() {
        assertEquals(0x2ECC71, DiscordConfigLoader.parseColor("#2ECC71", 0));
        assertEquals(0x22EECC, DiscordConfigLoader.parseColor("#2ec", 0));
        assertEquals(12345, DiscordConfigLoader.parseColor("12345", 0));
        assertEquals(0xABCDEF, DiscordConfigLoader.parseColor(0xABCDEF, 0));
        assertEquals(7, DiscordConfigLoader.parseColor("not-a-color", 7));
        assertEquals(7, DiscordConfigLoader.parseColor(null, 7));
    }

    @Test
    void malformedYamlThrowsIOException() {
        assertThrows(java.io.IOException.class, () ->
                DiscordConfigLoader.loadOrCreate(write("enabled: [unclosed\n")));
    }

    @Test
    void emptyFileYieldsDefaults() throws Exception {
        DiscordConfig cfg = DiscordConfigLoader.loadOrCreate(write(""));
        assertFalse(cfg.enabled);
        assertEquals("McGit", cfg.username);
    }
}
