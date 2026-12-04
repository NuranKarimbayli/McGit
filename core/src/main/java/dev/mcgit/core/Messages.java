package dev.mcgit.core;

import java.util.LinkedHashMap;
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

    /**
     * {@link #t(String)} plus {@code {name}} → {@code value} substitution.
     * Single pass over the template: a substituted value containing
     * {@code {other}} text is inserted literally and never re-scanned, so
     * user-controlled values (commit messages, branch names) cannot
     * trigger chained replacements.
     */
    public String t(String key, String... placeholders) {
        String s = t(key);
        if (placeholders == null || placeholders.length < 2) {
            return s;
        }
        Map<String, String> map = new LinkedHashMap<>();
        for (int i = 0; i + 1 < placeholders.length; i += 2) {
            // Null placeholder values become "" — String.replace would NPE.
            map.put("{" + placeholders[i] + "}",
                    placeholders[i + 1] == null ? "" : placeholders[i + 1]);
        }
        StringBuilder sb = new StringBuilder(s.length());
        int pos = 0;
        while (pos < s.length()) {
            int open = s.indexOf('{', pos);
            if (open < 0) {
                break;
            }
            int close = s.indexOf('}', open + 1);
            if (close < 0) {
                break;
            }
            String token = s.substring(open, close + 1);
            String repl = map.get(token);
            sb.append(s, pos, open);
            // Unknown placeholders pass through untouched.
            sb.append(repl != null ? repl : token);
            pos = close + 1;
        }
        sb.append(s, pos, s.length());
        return sb.toString();
    }

    /** Empty table — used when language loading fails entirely. */
    public static Messages empty() {
        return new Messages(Map.of());
    }

    static Messages of(Map<String, String> table) {
        return new Messages(table);
    }
}
