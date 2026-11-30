package dev.mcgit.core;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Redacts values of secret-looking keys before file contents are committed.
 *
 * <p>Only applied to text config-like files (see {@link #TEXT_EXTENSIONS}).
 * Works on a per-line basis: a line is considered a secret assignment when
 * its key contains a secret keyword (password, token, api key, webhook, ...)
 * followed by a ':' or '=' separator. The value token is replaced with
 * {@code ********} while quotes, separators and trailing comments are kept.
 *
 * <p>This only changes what gets committed — files on disk are never modified.
 */
public final class SecretsScrubber {

    /** Placeholder written in place of a redacted value. */
    public static final String REDACTED = "********";

    private static final java.util.Set<String> TEXT_EXTENSIONS = java.util.Set.of(
            "yml", "yaml", "json", "properties", "conf", "cfg", "ini", "toml", "txt", "xml",
            // Secret-adjacent extensions: .env files, key stores, forwarding.secret etc.
            // Binary sniffing in scrub() still protects non-text content.
            "env", "secret", "token", "key", "pem"
    );

    /**
     * Built-in key fragments (matched case-insensitively against the key name).
     * Users can extend via {@code secrets.extra-key-patterns} in mcgit.yml.
     */
    private static final List<String> BUILTIN_KEY_FRAGMENTS = List.of(
            "password", "passwd", "pwd",
            "secret",
            "token",
            "api_key", "apikey", "api-key",
            "private_key", "privatekey", "private-key",
            "access_key", "accesskey", "access-key",
            "auth_key", "authkey", "auth-key",
            "credential",
            "webhook",
            "session_key", "sessionkey", "session-key",
            "client_secret", "clientsecret"
    );

    private final McGitConfig.SecretsMode mode;
    private final Pattern keyPattern;

    public SecretsScrubber(McGitConfig config) {
        this.mode = config.secretsMode;
        this.keyPattern = buildKeyPattern(config.extraSecretKeyPatterns);
    }

    public boolean isActive() {
        return mode == McGitConfig.SecretsMode.STRICT;
    }

    /** Whether this repo-relative path is a candidate for scrubbing. */
    public boolean appliesTo(String repoRelativePath) {
        if (!isActive()) {
            return false;
        }
        int dot = repoRelativePath.lastIndexOf('.');
        if (dot < 0) {
            return false;
        }
        return TEXT_EXTENSIONS.contains(repoRelativePath.substring(dot + 1).toLowerCase());
    }

    /**
     * Returns scrubbed content, or the original bytes if nothing changed.
     * Never returns null.
     */
    public byte[] scrub(String repoRelativePath, byte[] content) {
        if (!appliesTo(repoRelativePath)) {
            return content;
        }
        // Binary guard: a NUL byte in the first 8 KiB means this is not text —
        // rewriting it as UTF-8 would corrupt the committed blob and leave the
        // worktree permanently "dirty" in STRICT mode.
        int probeLen = Math.min(content.length, 8192);
        for (int i = 0; i < probeLen; i++) {
            if (content[i] == 0) {
                return content;
            }
        }
        // Strict UTF-8 decode: ISO-8859/UTF-16 configs must pass through
        // untouched rather than being mangled into the committed blob.
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(content))
                    .toString();
        } catch (CharacterCodingException e) {
            return content;
        }
        // Cheap bail-out: no key-like separator at all.
        if (text.indexOf(':') < 0 && text.indexOf('=') < 0) {
            return content;
        }
        String[] lines = text.split("\n", -1);
        boolean changed = false;
        for (int i = 0; i < lines.length; i++) {
            String scrubbed = scrubLine(lines[i]);
            if (!scrubbed.equals(lines[i])) {
                lines[i] = scrubbed;
                changed = true;
            }
        }
        if (!changed) {
            return content;
        }
        return String.join("\n", lines).getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Scrubs arbitrary text line-by-line with the same key/value rules as
     * {@link #scrub} — used for outbound text (e.g. Discord webhook payloads)
     * where there is no file extension to gate on. Only lines that look like
     * {@code secret-key: value} assignments are touched.
     */
    public String scrubFreeText(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        String[] lines = text.split("\n", -1);
        boolean changed = false;
        for (int i = 0; i < lines.length; i++) {
            String scrubbed = scrubLine(lines[i]);
            if (!scrubbed.equals(lines[i])) {
                lines[i] = scrubbed;
                changed = true;
            }
        }
        return changed ? String.join("\n", lines) : text;
    }

    /**
     * Scrubs a single line if it is a {@code key: value} or {@code key=value}
     * assignment whose key looks secret. Returns the line unchanged otherwise.
     */
    String scrubLine(String line) {
        Matcher m = KEY_LINE.matcher(line);
        if (!m.matches()) {
            return line;
        }
        String key = m.group("key");
        if (!keyPattern.matcher(key).find()) {
            return line;
        }

        int valueStart = m.end("sep");
        String rest = line.substring(valueStart);

        // Skip leading whitespace before the value.
        int i = 0;
        while (i < rest.length() && (rest.charAt(i) == ' ' || rest.charAt(i) == '\t')) {
            i++;
        }
        if (i >= rest.length()) {
            return line; // empty value — leave alone
        }

        int tokenStart = valueStart + i;
        int tokenEnd = findValueEnd(line, tokenStart);
        if (tokenEnd <= tokenStart) {
            return line;
        }

        String token = line.substring(tokenStart, tokenEnd);
        char quote = token.charAt(0);
        String replacement = (quote == '"' || quote == '\'')
                ? quote + REDACTED + quote
                : REDACTED;
        return line.substring(0, tokenStart) + replacement + line.substring(tokenEnd);
    }

    /**
     * Finds the end index (exclusive) of the value token starting at
     * {@code start}. Handles quoted strings and stops unquoted values at
     * comments ({@code #}, {@code ;}, {@code //}) or structural chars.
     */
    private static int findValueEnd(String line, int start) {
        char c = line.charAt(start);
        if (c == '"' || c == '\'') {
            int i = start + 1;
            while (i < line.length()) {
                if (line.charAt(i) == '\\' && i + 1 < line.length()) {
                    i += 2;
                    continue;
                }
                if (line.charAt(i) == c) {
                    return i + 1; // include closing quote
                }
                i++;
            }
            return line.length(); // unterminated — take rest
        }
        // Unquoted: read until comment marker or end of line.
        int i = start;
        while (i < line.length()) {
            char ch = line.charAt(i);
            if (ch == '#') {
                // '#' only starts a comment when preceded by whitespace or at value start.
                if (i == start || Character.isWhitespace(line.charAt(i - 1))) {
                    break;
                }
            }
            if (ch == ';') {
                break;
            }
            // '//' starts a comment only at a word boundary — URLs like
            // https://… have it mid-token and must not be truncated.
            if (ch == '/' && i + 1 < line.length() && line.charAt(i + 1) == '/'
                    && (i == start || Character.isWhitespace(line.charAt(i - 1)))) {
                break;
            }
            i++;
        }
        // Trim trailing whitespace from the token.
        int end = i;
        while (end > start && Character.isWhitespace(line.charAt(end - 1))) {
            end--;
        }
        return end;
    }

    /**
     * Matches {@code key<sep>} at line start. Key may be bare, single- or
     * double-quoted (JSON/YAML), and may contain dots, dashes, underscores.
     */
    private static final Pattern KEY_LINE = Pattern.compile(
            "^(?<lead>\\s*[\"']?)(?<key>[A-Za-z0-9_.\\-/ ]*?)(?<trail>[\"']?)\\s*(?<sep>[:=])\\s*(?<value>.*)$"
    );

    private static Pattern buildKeyPattern(List<String> extraFragments) {
        List<String> fragments = new ArrayList<>(BUILTIN_KEY_FRAGMENTS);
        fragments.addAll(extraFragments);
        StringBuilder sb = new StringBuilder("(?i).*(");
        for (int i = 0; i < fragments.size(); i++) {
            if (i > 0) {
                sb.append('|');
            }
            // Fragment may be a regex already; wrap defensively.
            sb.append("(?:").append(fragments.get(i)).append(')');
        }
        sb.append(").*");
        return Pattern.compile(sb.toString());
    }
}
