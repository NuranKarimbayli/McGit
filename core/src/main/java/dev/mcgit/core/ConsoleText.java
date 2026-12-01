package dev.mcgit.core;

/**
 * Strips legacy color codes ({@code §x} and {@code &x}) from strings before
 * they are written to server/proxy console logs — most console loggers print
 * the raw characters literally instead of rendering colors.
 */
public final class ConsoleText {

    private static final String LEGACY_CODES = "0123456789abcdefklmnor";

    private ConsoleText() {
    }

    /**
     * Removes {@code §<code>} and {@code &<code>} sequences, returning plain
     * console-safe text. Non-color uses of {@code &} (e.g. {@code AT&T}) are
     * preserved because only valid code letters are stripped.
     */
    public static String strip(String s) {
        if (s == null || s.isEmpty()) {
            return s == null ? "" : s;
        }
        StringBuilder out = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c == '§' || c == '&') && i + 1 < s.length()
                    && LEGACY_CODES.indexOf(Character.toLowerCase(s.charAt(i + 1))) >= 0) {
                i++; // drop the code letter too
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }
}
