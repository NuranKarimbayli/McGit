package dev.mcgit.core;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/** Tests for {@link DiscordNotifier} — URL resolution, payload building, HTTP. */
class DiscordNotifierTest {

    @TempDir
    Path dir;

    private static final McGitLogger QUIET = new McGitLogger() {
        public void debug(String m) { }
        public void info(String m) { }
        public void warn(String m) { }
        public void error(String m) { }
        public void error(String m, Throwable t) { }
    };

    private DiscordNotifier notifier(Path configFile, McGitCore core) {
        return new DiscordNotifier(configFile, QUIET, "test-server", "bukkit", core);
    }

    private DiscordNotifier notifierNoCore() {
        return new DiscordNotifier(dir.resolve("discord.yml"), QUIET,
                "test-server", "bukkit", null);
    }

    // ---- webhook URL resolution ----

    @Test
    void resolveWebhookUrlHandlesLiteralBlankAndEnv() {
        assertEquals("", DiscordNotifier.resolveWebhookUrl(null));
        assertEquals("", DiscordNotifier.resolveWebhookUrl("   "));
        assertEquals("https://discord.com/api/webhooks/1/x",
                DiscordNotifier.resolveWebhookUrl("  https://discord.com/api/webhooks/1/x  "));
        // ${UNSET_VAR} resolves to blank — never sent anywhere.
        assertEquals("", DiscordNotifier.resolveWebhookUrl("${MCGIT_TEST_UNSET_VAR_9f3a}"));
    }

    // ---- duration formatting ----

    @Test
    void formatDuration() {
        assertEquals("0ms", DiscordNotifier.formatDuration(0));
        assertEquals("999ms", DiscordNotifier.formatDuration(999));
        assertEquals("1.0s", DiscordNotifier.formatDuration(1000));
        assertEquals("2.5s", DiscordNotifier.formatDuration(2500));
    }

    // ---- payload building ----

    @Test
    void payloadRendersPlaceholdersAndEmbeds() {
        DiscordNotifier n = notifierNoCore();
        DiscordConfig cfg = DiscordConfig.defaults();
        DiscordConfig.Embed embed = new DiscordConfig.Embed(
                "Backup {server} on {platform}",
                "branch={branch} files={files-changed} +{insertions}/-{deletions} {duration} {trigger}",
                0x123456, "", "", "", true,
                java.util.List.of(new DiscordConfig.EmbedField("Commit", "`{short-commit}`", true)));
        BackupResult r = BackupResult.success("abcdef1234567890", true)
                .withMeta(BackupTrigger.AUTO, new BackupStats(3, 10, 2), 1500);

        String json = n.buildPayload(cfg, embed, "", r);

        // No core → branch falls back to "?", commit/short-commit render.
        assertTrue(json.contains("\"username\":\"McGit\""));
        assertTrue(json.contains("Backup test-server on bukkit"));
        assertTrue(json.contains("branch=?"));
        assertTrue(json.contains("files=3 +10/-2"));
        assertTrue(json.contains("1.5s"));
        assertTrue(json.contains("auto"));
        assertTrue(json.contains("`abcdef1`")); // short-commit
        assertTrue(json.contains("\"color\":1193046")); // 0x123456
        assertTrue(json.contains("\"timestamp\":"));
        assertTrue(json.contains("\"inline\":true"));
        // No mention configured → no top-level content field.
        assertFalse(json.contains("\"content\""));
    }

    @Test
    @SuppressWarnings("unchecked")
    void payloadIsValidJsonIncludingFooter() {
        // Regression: the footer object used to emit a trailing comma
        // ("footer":{"text":"x",}) → Discord 400 "invalid JSON".
        DiscordNotifier n = notifierNoCore();
        DiscordConfig cfg = DiscordConfig.defaults();
        BackupResult r = BackupResult.success("abcdef1234567890", true)
                .withMeta(BackupTrigger.MANUAL, new BackupStats(1, 2, 3), 900);

        // Default success embed HAS a footer — exercises the fixed path.
        String json = n.buildPayload(cfg, cfg.success, "", r);
        Map<String, Object> parsed = new org.yaml.snakeyaml.Yaml().load(json);
        assertNotNull(parsed);
        assertEquals("McGit", parsed.get("username"));
        List<Map<String, Object>> embeds =
                (List<Map<String, Object>>) parsed.get("embeds");
        assertEquals(1, embeds.size());
        Map<String, Object> embed = embeds.get(0);
        assertTrue(embed.get("title").toString().contains("test-server"));
        assertNotNull(embed.get("footer"));
        assertTrue(embed.get("footer").toString().contains("abcdef1"));
        assertFalse(json.contains("\",}") || json.contains("\",]"));
    }

    @Test
    void payloadEscapesJsonAndRendersError() {
        DiscordNotifier n = notifierNoCore();
        DiscordConfig cfg = DiscordConfig.defaults();
        DiscordConfig.Embed embed = cfg.failure;
        BackupResult r = BackupResult.of(BackupResult.Status.FAILED,
                "push \"rejected\"\nline2").withMeta(BackupTrigger.MANUAL,
                BackupStats.EMPTY, 42);

        String json = n.buildPayload(cfg, embed, "<@&123>", r);

        assertTrue(json.contains("\"content\":\"<@&123>\""));
        assertTrue(json.contains("push \\\"rejected\\\"\\nline2"));
        assertTrue(json.contains("\"color\":15158332")); // 0xE74C3C
    }

    // ---- scrubbing ----

    @Test
    void payloadScrubsSecretKeyValuePairs() throws Exception {
        // Started core gives us a STRICT-mode scrubber (the default).
        Path cfgFile = dir.resolve("mcgit.yml");
        Files.writeString(cfgFile, """
                repo:
                  url: "https://example.invalid/repo.git"
                  auto-push: false
                git:
                  auto-push: false
                """);
        McGitCore core = new McGitCore(dir, cfgFile, QUIET);
        core.start();
        try {
            DiscordNotifier n = notifier(cfgFile, core);
            DiscordConfig cfg = DiscordConfig.defaults();
            DiscordConfig.Embed embed = new DiscordConfig.Embed(
                    "fail", "{error}", 0, "", "", "", false, java.util.List.of());
            // scrubFreeText redacts lines that begin with a secret key=value
            // assignment — the same contract the file scrubber uses.
            BackupResult r = BackupResult.of(BackupResult.Status.FAILED,
                    "password: hunter2\npush failed").withMeta(
                    BackupTrigger.MANUAL, BackupStats.EMPTY, 10);

            String json = n.buildPayload(cfg, embed, "", r);
            assertFalse(json.contains("hunter2"));
            assertTrue(json.contains("********"));
        } finally {
            core.close();
        }
    }

    /**
     * URL credentials must be stripped from outbound embeds even when
     * secrets.mode is RAW — Discord is a third party, so the payload gets
     * defense-in-depth scrubbing regardless of the file-commit mode.
     */
    @Test
    void payloadStripsUrlCredentialsEvenInRawMode() throws Exception {
        Path cfgFile = dir.resolve("mcgit.yml");
        Files.writeString(cfgFile, """
                repo:
                  url: "https://example.invalid/repo.git"
                  auto-push: false
                git:
                  auto-push: false
                secrets:
                  mode: raw
                """);
        McGitCore core = new McGitCore(dir, cfgFile, QUIET);
        core.start();
        try {
            DiscordNotifier n = notifier(cfgFile, core);
            DiscordConfig cfg = DiscordConfig.defaults();
            DiscordConfig.Embed embed = new DiscordConfig.Embed(
                    "fail", "{error}", 0, "", "", "", false, java.util.List.of());
            BackupResult r = BackupResult.of(BackupResult.Status.FAILED,
                    "push failed: https://x-access-token:ghp_secret9@github.com/o/r.git")
                    .withMeta(BackupTrigger.MANUAL, BackupStats.EMPTY, 10);

            String json = n.buildPayload(cfg, embed, "", r);
            assertFalse(json.contains("ghp_secret9"),
                    "repo credentials must never reach Discord: " + json);
            assertTrue(json.contains("github.com"), "host should survive: " + json);
        } finally {
            core.close();
        }
    }

    // ---- onResult gating (no HTTP — disabled/unconfigured must no-op) ----

    @Test
    void onResultNoOpsWhenDisabledOrUnconfigured() {
        DiscordNotifier n = notifierNoCore(); // discord.yml doesn't exist → disabled defaults
        // Must not throw or enqueue anything.
        n.onResult(BackupResult.success("abc", true));
        n.onResult(BackupResult.of(BackupResult.Status.FAILED, "boom"));
        n.close();
    }

    @Test
    void onResultNoOpsForNonHttpsWebhook() throws Exception {
        Path cfgFile = dir.resolve("discord.yml");
        Files.writeString(cfgFile, """
                enabled: true
                webhook-url: "http://127.0.0.1:1/not-https"
                """);
        DiscordNotifier n = notifier(cfgFile, null);
        n.onResult(BackupResult.success("abc", true));
        n.close(); // returns quickly — nothing was ever submitted
    }

    // ---- real HTTP delivery ----

    @Test
    void postDeliversJsonToWebhook() throws Exception {
        AtomicReference<String> received = new AtomicReference<>();
        CountDownLatch latch = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/hook", ex -> {
            try {
                received.set(new String(ex.getRequestBody().readAllBytes(),
                        StandardCharsets.UTF_8));
                ex.sendResponseHeaders(204, -1);
            } catch (IOException ignored) {
            } finally {
                ex.close();
                latch.countDown();
            }
        });
        server.start();
        try {
            DiscordNotifier n = notifierNoCore();
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/hook";
            n.post(url, "{\"test\":true}");
            assertTrue(latch.await(10, TimeUnit.SECONDS), "webhook POST never arrived");
            assertEquals("{\"test\":true}", received.get());
            n.close();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void postLogsWarningOnHttpError() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/hook", ex -> {
            ex.sendResponseHeaders(500, -1);
            ex.close();
        });
        server.start();
        try {
            DiscordNotifier n = notifierNoCore();
            // Should not throw — failures only log.
            n.post("http://127.0.0.1:" + server.getAddress().getPort() + "/hook", "{}");
            n.close();
        } finally {
            server.stop(0);
        }
    }
}
