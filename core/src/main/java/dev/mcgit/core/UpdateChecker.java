package dev.mcgit.core;

import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.CloseableHttpResponse;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.apache.hc.core5.util.Timeout;
import org.yaml.snakeyaml.Yaml;

import java.io.Closeable;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Checks GitHub Releases for a newer McGit version. The HTTP call runs on a
 * dedicated daemon thread ({@code mcgit-update}) with 5s timeouts, so it can
 * never block a server thread or a backup; failures (offline, rate-limited,
 * API changes) are logged at debug level and silently ignored.
 *
 * <p>Adapters call {@link #check()} on startup and on their configured
 * interval, then read {@link #latest()} to notify players on join.
 */
public final class UpdateChecker implements Closeable {

    /** A detected newer release. */
    public record UpdateInfo(String tag, String url) {
        /** One-line human/console description of the available update. */
        public String describe(String currentVersion) {
            return "There is a newer version of McGit available: " + tag
                    + " (you are running " + currentVersion + "). Download: " + url;
        }
    }

    private static final String DEFAULT_API =
            "https://api.github.com/repos/NuranKarimbayli/McGit/releases/latest";
    private static final long HTTP_TIMEOUT_SECONDS = 5;

    private final String apiUrl;
    private final String currentVersion;
    private final McGitLogger log;

    private final AtomicBoolean inFlight = new AtomicBoolean(false);
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "mcgit-update");
        t.setDaemon(true);
        return t;
    });
    private volatile CloseableHttpClient http;
    /** Last detected newer release; null when running the latest version. */
    private volatile UpdateInfo latest;

    public UpdateChecker(String currentVersion, McGitLogger log) {
        this(DEFAULT_API, currentVersion, log);
    }

    /** Test/alternate-remote constructor. */
    public UpdateChecker(String apiUrl, String currentVersion, McGitLogger log) {
        this.apiUrl = apiUrl;
        this.currentVersion = currentVersion;
        this.log = log;
    }

    /** The newest release found so far, or null if none/none newer. */
    public UpdateInfo latest() {
        return latest;
    }

    /**
     * Kicks off an asynchronous check. The returned future completes on the
     * {@code mcgit-update} thread with the {@link UpdateInfo} when a newer
     * release exists, or {@code null} otherwise — it never completes
     * exceptionally and never blocks the caller.
     */
    public CompletableFuture<UpdateInfo> check() {
        if (!inFlight.compareAndSet(false, true)) {
            return CompletableFuture.completedFuture(latest);
        }
        CompletableFuture<UpdateInfo> result = new CompletableFuture<>();
        try {
            executor.submit(() -> {
                try {
                    result.complete(fetch());
                } catch (Throwable t) {
                    log.debug("McGit update check failed: " + t.getMessage());
                    result.complete(null);
                } finally {
                    inFlight.set(false);
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            // close() raced this check — without the reset, inFlight would
            // stay true forever and every later check() would short-circuit.
            inFlight.set(false);
            return CompletableFuture.completedFuture(latest);
        }
        return result;
    }

    private UpdateInfo fetch() throws Exception {
        HttpGet get = new HttpGet(apiUrl);
        get.setHeader("Accept", "application/vnd.github+json");
        get.setHeader("User-Agent", "McGit-UpdateChecker");
        try (CloseableHttpResponse resp = http().execute(get)) {
            int code = resp.getCode();
            if (code != 200) {
                // 403 = rate-limited, 404 = repo moved — both are fine to ignore.
                log.debug("McGit update check returned HTTP " + code);
                return latest;
            }
            String body = EntityUtils.toString(resp.getEntity(), StandardCharsets.UTF_8);
            return parseRelease(body);
        }
    }

    /**
     * Parses a GitHub {@code /releases/latest} JSON body and returns the
     * {@link UpdateInfo} when its {@code tag_name} is newer than the running
     * version. Returns {@code null} for unparseable bodies and for releases
     * that are not newer. Package-private for tests.
     */
    UpdateInfo parseRelease(String json) {
        Object raw;
        try {
            raw = new Yaml().load(json);
        } catch (Exception e) {
            log.debug("McGit update check: unparseable response");
            return null;
        }
        if (!(raw instanceof Map)) {
            return null;
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> map = (Map<String, Object>) raw;
        Object tagObj = map.get("tag_name");
        if (tagObj == null) {
            return null;
        }
        String tag = String.valueOf(tagObj).trim();
        if (!isNewer(currentVersion, tag)) {
            latest = null; // running latest (or newer) — clear any stale hit
            return null;
        }
        Object urlObj = map.get("html_url");
        String url = urlObj != null ? String.valueOf(urlObj)
                : "https://github.com/NuranKarimbayli/McGit/releases";
        UpdateInfo info = new UpdateInfo(tag, url);
        latest = info;
        return info;
    }

    /**
     * Compares dotted versions ({@code "0.2.11"}, {@code "v0.2.11"},
     * {@code "0.2.11-SNAPSHOT"}). Returns true when {@code candidate} is
     * strictly newer than {@code current}.
     */
    public static boolean isNewer(String current, String candidate) {
        if (current == null || current.isBlank()) {
            return false; // unknown running version — never claim an update
        }
        int[] c = parseVersion(current);
        int[] n = parseVersion(candidate);
        int len = Math.max(c.length, n.length);
        for (int i = 0; i < len; i++) {
            int cv = i < c.length ? c[i] : 0;
            int nv = i < n.length ? n[i] : 0;
            if (nv != cv) {
                return nv > cv;
            }
        }
        return false;
    }

    /** {@code "v0.2.11"} → {@code {0,2,11}}; non-numeric segments count as 0. */
    static int[] parseVersion(String version) {
        if (version == null) {
            return new int[0];
        }
        String s = version.trim();
        if (s.startsWith("v") || s.startsWith("V")) {
            s = s.substring(1);
        }
        // Drop pre-release/build suffixes: 0.2.11-rc1+build → 0.2.11
        int cut = s.length();
        int dash = s.indexOf('-');
        int plus = s.indexOf('+');
        if (dash >= 0) cut = Math.min(cut, dash);
        if (plus >= 0) cut = Math.min(cut, plus);
        s = s.substring(0, cut);

        String[] parts = s.split("\\.");
        int[] out = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            String p = parts[i].trim();
            int digits = 0;
            while (digits < p.length() && Character.isDigit(p.charAt(digits))) {
                digits++;
            }
            try {
                out[i] = digits > 0 ? Integer.parseInt(p.substring(0, digits)) : 0;
            } catch (NumberFormatException e) {
                out[i] = 0;
            }
        }
        return out;
    }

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

    @Override
    public void close() {
        CloseableHttpClient c = http;
        if (c != null) {
            try {
                c.close();
            } catch (IOException ignored) {
            }
        }
        executor.shutdown();
        try {
            if (!executor.awaitTermination(2, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            executor.shutdownNow();
        }
    }
}
