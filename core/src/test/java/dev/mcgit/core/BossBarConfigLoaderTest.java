package dev.mcgit.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/** Tests for {@link BossBarConfigLoader} — defaults, custom values, fallbacks. */
class BossBarConfigLoaderTest {

    @TempDir
    Path dir;

    private Path write(String yaml) throws Exception {
        Path f = dir.resolve("bossbar.yml");
        Files.writeString(f, yaml);
        return f;
    }

    @Test
    void missingFileGeneratesDefault() throws Exception {
        Path f = dir.resolve("bossbar.yml");
        BossBarConfig cfg = BossBarConfigLoader.loadOrCreate(f);

        assertTrue(Files.exists(f), "default bossbar.yml should be generated");
        String text = Files.readString(f);
        assertTrue(text.contains("enabled: true"));
        assertTrue(text.contains("stages:"));
        assertTrue(text.contains("sounds:"));
        assertTrue(cfg.enabled);
        assertEquals("ops", cfg.audience);
        assertEquals(5, cfg.hideDelaySeconds);
        assertTrue(cfg.animate);
        // Every phase has a stage with a valid color/style.
        for (BackupPhase p : BackupPhase.values()) {
            BossBarConfig.Stage s = cfg.stage(p);
            assertNotNull(s);
            assertFalse(s.title().isBlank());
        }
    }

    @Test
    void customValuesAreParsed() throws Exception {
        BossBarConfig cfg = BossBarConfigLoader.loadOrCreate(write("""
                enabled: false
                audience: all
                notify-permission: "mcgit.alerts"
                hide-delay-seconds: 12
                animate: false
                stages:
                  pushing:
                    title: "Pushing {branch} {commit}"
                    color: "PINK"
                    style: "SEGMENTED_20"
                sounds:
                  on-success:
                    sound: "ENTITY_PLAYER_LEVELUP"
                    volume: 0.5
                    pitch: 1.5
                """));

        assertFalse(cfg.enabled);
        assertEquals("all", cfg.audience);
        assertEquals("mcgit.alerts", cfg.notifyPermission);
        assertEquals(12, cfg.hideDelaySeconds);
        assertFalse(cfg.animate);

        BossBarConfig.Stage pushing = cfg.stage(BackupPhase.PUSHING);
        assertEquals("Pushing {branch} {commit}", pushing.title());
        assertEquals("PINK", pushing.color());
        assertEquals("SEGMENTED_20", pushing.style());
        // Unspecified phases fall back to builder defaults.
        assertNotNull(cfg.stage(BackupPhase.SAVING_WORLDS));

        BossBarConfig.Sound s = cfg.sound("on-success");
        assertNotNull(s);
        assertEquals("ENTITY_PLAYER_LEVELUP", s.sound());
        assertEquals(0.5f, s.volume(), 0.001f);
        assertEquals(1.5f, s.pitch(), 0.001f);
        assertTrue(s.isValid());
        // Unspecified events are absent (adapter treats as silent).
        assertNull(cfg.sound("on-error"));
    }

    @Test
    void invalidValuesFallBack() throws Exception {
        BossBarConfig cfg = BossBarConfigLoader.loadOrCreate(write("""
                audience: "everyone"
                hide-delay-seconds: -3
                stages:
                  committing:
                    title: "x"
                    color: "CHARTREUSE"
                    style: "WIGGLY"
                sounds:
                  on-start:
                    sound: "NOT_A_SOUND"
                    volume: 9.9
                    pitch: -5
                """));

        assertEquals("ops", cfg.audience, "unknown audience falls back to ops");
        assertEquals(1, cfg.hideDelaySeconds, "negative delay clamped to >=1");

        BossBarConfig.Stage committing = cfg.stage(BackupPhase.COMMITTING);
        assertEquals("BLUE", committing.color(), "invalid color falls back");
        assertEquals("SOLID", committing.style(), "invalid style falls back");
        assertEquals("x", committing.title(), "title is kept verbatim");

        BossBarConfig.Sound s = cfg.sound("on-start");
        assertEquals("NOT_A_SOUND", s.sound(), "name kept — adapter validates");
        assertEquals(1.0f, s.volume(), 0.001f, "volume clamped to 1");
        assertEquals(0.0f, s.pitch(), 0.001f, "pitch clamped to 0");
    }

    @Test
    void malformedYamlThrowsIOException() throws Exception {
        Path f = write("enabled: [unclosed\n  bad: : :\n");
        assertThrows(java.io.IOException.class,
                () -> BossBarConfigLoader.loadOrCreate(f));
    }

    @Test
    void emptyFileYieldsDefaults() throws Exception {
        BossBarConfig cfg = BossBarConfigLoader.loadOrCreate(write(""));
        assertTrue(cfg.enabled);
        assertEquals("ops", cfg.audience);
    }
}
