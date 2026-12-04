package dev.mcgit.core;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * Renders the configured {@code git.commit-message} template into the final
 * git commit message. Pure and platform-agnostic — adapters supply an
 * {@link EnvSnapshot} for the platform-dependent placeholders.
 *
 * <p>Supported placeholders:
 * <ul>
 *   <li>{@code {timestamp}} {@code yyyy-MM-dd HH:mm:ss}</li>
 *   <li>{@code {date}} {@code yyyy-MM-dd}, {@code {time}} {@code HH:mm:ss}</li>
 *   <li>{@code {branch}} active git branch</li>
 *   <li>{@code {hostname}} / {@code {server}} machine or proxy hostname</li>
 *   <li>{@code {worlds-count}} loaded world count, or {@code n/a} on proxies</li>
 *   <li>{@code {platform}} adapter platform id</li>
 * </ul>
 * Unknown {@code {...}} tokens are left untouched. A null/blank template
 * falls back to {@link #DEFAULT}.
 */
public final class CommitTemplate {

    public static final String DEFAULT = "mcgit backup {timestamp}";

    private CommitTemplate() {
    }

    public static String render(String template, String branch, EnvSnapshot env) {
        String tpl = template == null || template.isBlank() ? DEFAULT : template;
        if (env == null) {
            env = EnvSnapshot.FALLBACK;
        }
        LocalDateTime now = LocalDateTime.now();
        String hostname = sanitize(env.hostname());
        String platform = sanitize(env.platform());
        String worlds = env.worldsCount() != null
                ? String.valueOf(env.worldsCount()) : "n/a";
        return tpl
                .replace("{timestamp}", now.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")))
                .replace("{date}", now.format(DateTimeFormatter.ofPattern("yyyy-MM-dd")))
                .replace("{time}", now.format(DateTimeFormatter.ofPattern("HH:mm:ss")))
                .replace("{branch}", sanitize(branch))
                .replace("{hostname}", hostname)
                .replace("{server}", hostname)
                .replace("{worlds-count}", worlds)
                .replace("{platform}", platform);
    }

    /**
     * Removes control characters (incl. newlines), legacy color marks and
     * surrounding whitespace so a hostile/odd value can't break the single-
     * line git commit message. Null renders as empty.
     */
    private static String sanitize(String v) {
        if (v == null) {
            return "";
        }
        return v.replaceAll("\\p{Cntrl}", "").trim();
    }
}
