package dev.mcgit.core;

import java.net.InetAddress;

/**
 * Platform environment values substituted into commit-message templates
 * ({@code {hostname}}, {@code {worlds-count}}, {@code {platform}}, …).
 * Supplied by each adapter via {@code McGitCore.setEnvSupplier} and read on
 * the git worker thread at commit time.
 *
 * @param hostname    machine/proxy hostname; sanitized before use
 * @param worldsCount loaded world count, or {@code null} on platforms
 *                    without worlds (Velocity/BungeeCord → rendered "n/a")
 * @param platform    platform id, e.g. {@code "bukkit"}, {@code "velocity"}
 */
public record EnvSnapshot(String hostname, Integer worldsCount, String platform) {

    /** Used when no adapter supplier is installed or it throws. */
    public static final EnvSnapshot FALLBACK =
            new EnvSnapshot("unknown", null, "unknown");

    /**
     * Best-effort local hostname via {@link InetAddress}; falls back to
     * {@code "unknown"} when the name can't be resolved (no network, weird
     * container hosts, etc.). Never throws.
     */
    public static String localHostname() {
        try {
            String name = InetAddress.getLocalHost().getHostName();
            return name == null || name.isBlank() ? "unknown" : name.trim();
        } catch (Exception e) {
            return "unknown";
        }
    }
}
