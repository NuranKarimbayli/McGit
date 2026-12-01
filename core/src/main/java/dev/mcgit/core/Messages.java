package dev.mcgit.core;

import java.util.Map;

/**
 * Immutable lookup table of localized UI strings produced by
 * {@link LanguageManager}. Values keep legacy {@code &} color codes and
 * {@code {placeholder}} tokens already substituted by
 * {@link #t(String, String...)}; each adapter translates {@code &} into its
 * platform's format (§ on Bukkit/Bungee, MiniMessage on Velocity).
 */
public final class Messages {

    private final Map<String, String> table;

    private Messages(Map<String, String> table) {
        this.table = table;
    }

    /**
     * Returns the message for {@code key}, or the key itself when unknown —
     * a missing translation can never crash or print {@code null}.
     */
    public String t(String key) {
        String v = table.get(key);
        return v != null ? v : key;
    }

    /** {@link #t(String)} plus {@code {name}} → {@code value} substitution. */
    public String t(String key, String... placeholders) {
        String s = t(key);
        for (int i = 0; i + 1 < placeholders.length; i += 2) {
            // Null placeholder values become "" — String.replace would NPE.
            s = s.replace("{" + placeholders[i] + "}",
                    placeholders[i + 1] == null ? "" : placeholders[i + 1]);
        }
        return s;
    }

    /** Empty table — used when language loading fails entirely. */
    public static Messages empty() {
        return new Messages(Map.of());
    }

    static Messages of(Map<String, String> table) {
        return new Messages(table);
    }
}
