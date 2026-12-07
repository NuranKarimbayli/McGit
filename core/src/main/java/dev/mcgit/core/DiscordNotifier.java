package dev.mcgit.core;

import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.CloseableHttpResponse;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.io.entity.StringEntity;
import org.apache.hc.core5.util.Timeout;

import java.io.Closeable;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Discord webhook notifications for backup results. Implements
 * {@link BackupListener}: {@link #onResult(BackupResult)} fires on the git
 * thread and only enqueues work — the actual HTTP POST runs on a dedicated
 * daemon thread with 5s connect/response timeouts, so slow Discord servers
 * can never stall a backup or shutdown.
 *
 * <p>Safety: the webhook URL may be a literal or a {@code ${ENV_VAR}}
 * reference; blank/unresolved URLs no-op silently. Rendered embed text passes
 * through the {@link SecretsScrubber} so secret-looking values can never leak
 * into a channel. HTTP failures log a warning and never affect the backup
 * result.
 */
public final class DiscordNotifier implements BackupListener, Closeable {

    private static final Pattern ENV_REF = Pattern.compile("^\\$\\{([A-Za-z0-9_]+)}$");
    private static final long HTTP_TIMEOUT_SECONDS = 5;
    private static final long CLOSE_AWAIT_SECONDS = 3;

    private final Path configFile;
    private final McGitLogger log;
    private final String serverName;
    private final String platform;
    private final McGitCore core;

    private volatile DiscordConfig config;
    private final ExecutorService sender = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "mcgit-discord");
        t.setDaemon(true);
        return t;
    });
    private volatile CloseableHttpClient http;

    public DiscordNotifier(Path configFile, McGitLogger log,
                           String serverName, String platform, McGitCore core) {
        this.configFile = configFile;
        this.log = log;
        this.serverName = serverName;
        this.platform = platform;
        this.core = core;
        reload();
    }

    /** (Re)loads discord.yml. Safe to call from any thread. */
    public void reload() {
        try {
            config = DiscordConfigLoader.loadOrCreate(configFile);
            DiscordConfig c = config;
            log.info("Discord notifications " + (isEffectivelyEnabled(c) ? "enabled" : "disabled")
                    + " (webhook=" + (isEffectivelyEnabled(c) ? "configured" : "not set") + ")");
            // discord.yml lives inside the backed-up worktree — a literal
            // webhook URL is a bearer credential that RAW mode commits
            // verbatim. Warn so users prefer the ${ENV_VAR} form.
            if (c != null && c.enabled && isLiteralWebhookUrl(c.webhookUrl)) {
                log.warn("discord.yml uses a literal webhook URL — this file"
                        + " is committed to your repo and the URL lets anyone"
                        + " post to the channel. Prefer the ${ENV_VAR} form.");
            }
        } catch (Exception e) {
            log.warn("Failed to load discord.yml (" + e.getMessage()
                    + ") — Discord notifications disabled until next reload.");
            config = DiscordConfig.builder().enabled(false).build();
        }
    }

    private static boolean isEffectivelyEnabled(DiscordConfig c) {
        return c != null && c.enabled && !resolveWebhookUrl(c.webhookUrl).isBlank();
    }

    /** True when {@code raw} is a literal http(s) URL rather than {@code ${ENV_VAR}}. */
    private static boolean isLiteralWebhookUrl(String raw) {
        if (raw == null) {
            return false;
        }
        String s = raw.trim();
        return (s.startsWith("https://") || s.startsWith("http://"))
                && !ENV_REF.matcher(s).matches();
    }

    /** Resolves {@code ${ENV_VAR}} references; literal URLs pass through. */
    static String resolveWebhookUrl(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.trim();
        Matcher m = ENV_REF.matcher(s);
        if (m.matches()) {
            String env = System.getenv(m.group(1));
            return env == null ? "" : env.trim();
        }
        return s;
    }

    // ---- BackupListener ----

    @Override
    public void onPhase(BackupPhase phase) {
        // Progress phases are not notified — only terminal results.
    }

    @Override
    public void onResult(BackupResult result) {
        DiscordConfig cfg = config;
        if (cfg == null || !cfg.enabled || sender.isShutdown()) {
            return;
        }
        String url = resolveWebhookUrl(cfg.webhookUrl);
        if (url.isBlank() || !url.startsWith("https://")) {
            return; // unconfigured or invalid — silent no-op
        }
        if (result.trigger() == BackupTrigger.SHUTDOWN && !cfg.notifyOnShutdownBackup) {
            return;
        }

        DiscordConfig.Embed embed;
        String mention = "";
        switch (result.status()) {
            case SUCCESS -> {
                if (!cfg.notifyOnSuccess) return;
                embed = cfg.success;
            }
            case NOTHING_TO_COMMIT -> {
                if (!cfg.notifyOnNoChanges) return;
                embed = cfg.noChanges;
            }
            case FAILED, PUSH_REJECTED -> {
                if (!cfg.notifyOnFailure) return;
                embed = cfg.failure;
                mention = cfg.failureMention == null ? "" : cfg.failureMention.trim();
            }
            default -> { return; } // ALREADY_RUNNING / SHUTTING_DOWN — not worth a ping
        }

        String json = buildPayload(cfg, embed, mention, result);
        sender.submit(() -> post(url, json));
    }

    // ---- Payload construction (pure — unit-testable) ----

    /** Builds the webhook JSON for one result. Package-private for tests. */
    String buildPayload(DiscordConfig cfg, DiscordConfig.Embed embed,
                        String mention, BackupResult result) {
        Map<String, String> ctx = context(result);
        SecretsScrubber scrubber = core != null ? core.secretsScrubber() : null;

        StringBuilder sb = new StringBuilder(512);
        sb.append('{');
        kv(sb, "username", cfg.username);
        // Discord rejects blank optional strings — omit them entirely.
        if (cfg.avatarUrl != null && !cfg.avatarUrl.isBlank()) {
            kv(sb, "avatar_url", cfg.avatarUrl);
        }
        if (!mention.isBlank()) {
            kv(sb, "content", mention);
        }
        sb.append("\"embeds\":[{");
        String title = render(embed.title(), ctx, scrubber);
        String description = render(embed.description(), ctx, scrubber);
        if (!title.isBlank()) {
            kv(sb, "title", title);
        }
        if (!description.isBlank()) {
            kv(sb, "description", description);
        }
        sb.append("\"color\":").append(embed.color()).append(',');
        if (!embed.thumbnailUrl().isBlank()) {
            sb.append("\"thumbnail\":{\"url\":").append(json(embed.thumbnailUrl())).append("},");
        }
        // Discord requires footer.text — only emit a footer when text exists.
        if (embed.footerText() != null && !embed.footerText().isBlank()) {
            sb.append("\"footer\":{\"text\":")
                    .append(json(render(embed.footerText(), ctx, scrubber)));
            if (embed.footerIconUrl() != null && !embed.footerIconUrl().isBlank()) {
                sb.append(",\"icon_url\":").append(json(embed.footerIconUrl()));
            }
            sb.append("},");
        }
        if (embed.timestamp()) {
            sb.append("\"timestamp\":").append(json(Instant.now().toString())).append(',');
        }
        // Discord rejects fields with blank name or value — skip them.
        List<DiscordConfig.EmbedField> visible = embed.fields().stream()
                .filter(f -> {
                    String n = render(f.name(), ctx, scrubber);
                    String v = render(f.value(), ctx, scrubber);
                    return !n.isBlank() && !v.isBlank();
                }).toList();
        if (!visible.isEmpty()) {
            sb.append("\"fields\":[");
            for (int i = 0; i < visible.size(); i++) {
                DiscordConfig.EmbedField f = visible.get(i);
                if (i > 0) sb.append(',');
                sb.append('{');
                kv(sb, "name", render(f.name(), ctx, scrubber));
                kv(sb, "value", render(f.value(), ctx, scrubber));
                sb.append("\"inline\":").append(f.inline()).append('}');
            }
            sb.append("],");
        }
        // Remove the trailing comma before closing the embed object.
        if (sb.charAt(sb.length() - 1) == ',') {
            sb.setLength(sb.length() - 1);
        }
        sb.append("}]}");
        return sb.toString();
    }

    private Map<String, String> context(BackupResult r) {
        BackupStats s = r.stats();
        String commit = r.commitId() != null ? r.commitId() : "—";
        McGitConfig cfg = core != null ? core.config() : null;
        Map<String, String> ctx = new LinkedHashMap<>();
        ctx.put("server", serverName);
        ctx.put("platform", platform);
        ctx.put("branch", cfg != null && cfg.branch != null ? cfg.branch : "?");
        ctx.put("commit", commit);
        ctx.put("short-commit", commit.length() >= 7 ? commit.substring(0, 7) : commit);
        ctx.put("files-changed", s != null ? String.valueOf(s.filesChanged()) : "0");
        ctx.put("insertions", s != null ? String.valueOf(s.insertions()) : "0");
        ctx.put("deletions", s != null ? String.valueOf(s.deletions()) : "0");
        ctx.put("pushed", r.pushed() ? "yes" : "no");
        ctx.put("duration", formatDuration(r.durationMs()));
        ctx.put("trigger", r.trigger() != null
                ? r.trigger().name().toLowerCase(Locale.ROOT) : "manual");
        ctx.put("error", r.detail() != null ? r.detail() : "unknown error");
        ctx.put("timestamp", Instant.now().toString());
        return ctx;
    }

    /** Renders placeholders, then scrubs secret-looking values from the result. */
    private static String render(String template, Map<String, String> ctx,
                                 SecretsScrubber scrubber) {
        if (template == null) {
            return "";
        }
        String out = template;
        for (Map.Entry<String, String> e : ctx.entrySet()) {
            out = out.replace("{" + e.getKey() + "}", e.getValue());
        }
        // Free-text scrubbing + URL credential stripping run in BOTH modes —
        // Discord is a third party, so outbound embeds get defense-in-depth
        // even when file contents are committed verbatim (RAW).
        if (scrubber != null) {
            out = scrubber.scrubFreeText(out);
        }
        return GitService.redactSecrets(out);
    }

    static String formatDuration(long ms) {
        if (ms < 1000) {
            return ms + "ms";
        }
        return String.format(Locale.ROOT, "%.1fs", ms / 1000.0);
    }

    // ---- JSON helpers ----

    /** Appends {@code "name":"value",} — caller manages surrounding commas. */
    private static void kv(StringBuilder sb, String name, String value) {
        sb.append('\"').append(name).append("\":").append(json(value)).append(',');
    }

    private static String json(String s) {
        if (s == null) {
            return "\"\"";
        }
        StringBuilder sb = new StringBuilder(s.length() + 8);
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.append('"').toString();
    }

    // ---- HTTP delivery ----

    private CloseableHttpClient http() {
        CloseableHttpClient c = http;
        if (c == null) {
            synchronized (this) {
                c = http;
                if (c == null) {
                    c = HttpClients.custom()
                            .setDefaultRequestConfig(RequestConfig.custom()
                                    .setConnectTimeout(Timeout.ofSeconds(HTTP_TIMEOUT_SECONDS))
                                    .setConnectionRequestTimeout(Timeout.ofSeconds(HTTP_TIMEOUT_SECONDS))
                                    .setResponseTimeout(Timeout.ofSeconds(HTTP_TIMEOUT_SECONDS))
                                    .build())
                            .build();
                    http = c;
                }
            }
        }
        return c;
    }

    /** Sends one payload; package-private so tests can exercise it directly. */
    void post(String url, String json) {
        try {
            HttpPost post = new HttpPost(url);
            post.setEntity(new StringEntity(json, ContentType.APPLICATION_JSON));
            try (CloseableHttpResponse resp = http().execute(post)) {
                int code = resp.getCode();
                if (code < 200 || code >= 300) {
                    // Discord returns a JSON error body explaining the 400 —
                    // surface it so misconfigurations are self-diagnosing.
                    // Scrub + cap: a hostile or misconfigured endpoint could
                    // reflect the request URL (which embeds the webhook
                    // token in its path) back into our logs.
                    String body = resp.getEntity() != null
                            ? org.apache.hc.core5.http.io.entity.EntityUtils
                                    .toString(resp.getEntity(),
                                            java.nio.charset.StandardCharsets.UTF_8)
                            : "";
                    body = GitService.redactSecrets(body);
                    if (body.length() > 500) {
                        body = body.substring(0, 500) + "…";
                    }
                    log.warn("Discord webhook returned HTTP " + code
                            + (body.isBlank() ? "" : " — " + body));
                }
            }
        } catch (Exception e) {
            // Exception messages can embed the request URI — and the webhook
            // token lives in the URL path, which redactSecrets does NOT
            // strip. Remove the exact URL first, then generic scrubbing.
            String msg = e.getMessage() != null
                    ? e.getMessage() : e.getClass().getSimpleName();
            if (url != null) {
                msg = msg.replace(url, "***");
            }
            msg = GitService.redactSecrets(msg);
            if (msg.length() > 300) {
                msg = msg.substring(0, 300) + "…";
            }
            log.warn("Discord notification failed: " + msg);
        }
    }

    @Override
    public void close() {
        CloseableHttpClient c = http;
        if (c != null) {
            try {
                c.close();
            } catch (IOException ignored) {
            }
        }
        sender.shutdown();
        try {
            if (!sender.awaitTermination(CLOSE_AWAIT_SECONDS, TimeUnit.SECONDS)) {
                sender.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            sender.shutdownNow();
        }
    }
}
