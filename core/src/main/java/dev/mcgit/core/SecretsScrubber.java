package dev.mcgit.core;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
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
     * Secret-container extensions whose whole content may be credential
     * material with no {@code key: value} syntax at all. {@code .env} is
     * deliberately excluded — it is structured {@code KEY=value} data and a
     * bare-token rule would nuke legitimate single-variable files.
     */
    private static final java.util.Set<String> BARE_SECRET_EXTENSIONS = java.util.Set.of(
            "secret", "token", "key", "pem"
    );

    /** Bounds for the bare-secret whole-file rule. */
    private static final int BARE_SECRET_MIN = 8;
    private static final int BARE_SECRET_MAX = 4096;

    /**
     * PEM armor blocks holding private key material:
     * {@code -----BEGIN <label> PRIVATE KEY[ BLOCK]----- … -----END <label>-----}.
     * Group 1 = BEGIN line, group 2 = key label (back-referenced so BEGIN/END
     * labels must match), group 3 = END line. Public armor (CERTIFICATE,
     * PUBLIC KEY) does not match.
     */
    private static final Pattern PEM_PRIVATE_KEY = Pattern.compile(
            "(-----BEGIN ((?:[A-Z0-9]+ )*PRIVATE KEY(?: BLOCK)?)-----)"
                    + "[\\s\\S]*?"
                    + "(-----END \\2-----)");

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
    /** Total secret values redacted across all scrub calls (diagnostics). */
    private final java.util.concurrent.atomic.AtomicInteger redactions =
            new java.util.concurrent.atomic.AtomicInteger();

    public SecretsScrubber(McGitConfig config) {
        this.mode = config.secretsMode;
        this.keyPattern = buildKeyPattern(config.extraSecretKeyPatterns);
    }

    public boolean isActive() {
        return mode == McGitConfig.SecretsMode.STRICT;
    }

    /** Cumulative count of redacted secret values since the last reset. */
    public int redactionCount() {
        return redactions.get();
    }

    /** Resets {@link #redactionCount()} — call before a measured pass. */
    public void resetRedactionCount() {
        redactions.set(0);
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
     * Whether {@code repoRelativePath} uses a secret-container extension
     * ({@code .key}, {@code .token}, {@code .secret}, {@code .pem}) whose
     * content may be a bare credential the line-based scrubber cannot parse.
     * Callers use this to warn when such a file was committed unscrubbed.
     */
    public boolean isSecretContainer(String repoRelativePath) {
        if (repoRelativePath == null) {
            return false;
        }
        int dot = repoRelativePath.lastIndexOf('.');
        if (dot < 0) {
            return false;
        }
        return BARE_SECRET_EXTENSIONS.contains(
                repoRelativePath.substring(dot + 1).toLowerCase(Locale.ROOT));
    }

    /**
     * Whole-file bare-secret check: the trimmed content must be a single
     * non-comment line of plausible credential length. Multi-line and
     * structured files are left to the line-based pass — callers should warn
     * via {@link #isSecretContainer} when nothing could be redacted.
     */
    private boolean isBareSecret(String repoRelativePath, String text) {
        if (!isSecretContainer(repoRelativePath)) {
            return false;
        }
        String trimmed = text.trim();
        if (trimmed.length() < BARE_SECRET_MIN || trimmed.length() > BARE_SECRET_MAX) {
            return false;
        }
        if (trimmed.indexOf('\n') >= 0 || trimmed.indexOf('\r') >= 0) {
            return false;
        }
        char first = trimmed.charAt(0);
        return first != '#' && first != ';' && !trimmed.startsWith("//");
    }

    /**
     * Replaces the base64 body of every PEM private-key armor block with
     * {@link #REDACTED}, preserving the BEGIN/END lines. Runs before the
     * line-based pass because armor contains no {@code key: value} syntax.
     */
    private String scrubPrivateKeyBlocks(String text) {
        Matcher m = PEM_PRIVATE_KEY.matcher(text);
        if (!m.find()) {
            return text;
        }
        StringBuilder sb = new StringBuilder(text.length());
        int pos = 0;
        do {
            sb.append(text, pos, m.start());
            sb.append(m.group(1)).append('\n').append(REDACTED).append('\n')
                    .append(m.group(3));
            pos = m.end();
            redactions.incrementAndGet();
        } while (m.find());
        sb.append(text, pos, text.length());
        return sb.toString();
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
        // PEM private-key armor first — armor bodies have no key:value
        // syntax, so the cheap bail-outs below would skip them entirely.
        String working = scrubPrivateKeyBlocks(text);
        boolean changed = !working.equals(text);

        // Bare-secret files (.key/.token/.secret/.pem): a single-line file
        // whose whole content is one credential gets fully redacted — there
        // is no key name for the line-based pass to match.
        if (!changed && isBareSecret(repoRelativePath, working)) {
            redactions.incrementAndGet();
            return (REDACTED + "\n").getBytes(StandardCharsets.UTF_8);
        }

        // Cheap bail-out: no key-like separator at all.
        if (!changed && working.indexOf(':') < 0 && working.indexOf('=') < 0) {
            return content;
        }
        String[] lines = working.split("\n", -1);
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
     * {@link #scrub} — used for outbound text (e.g. Discord webhook payloads,
     * custom commit messages) where there is no file extension to gate on.
     * Only lines that look like {@code secret-key: value} assignments are
     * touched.
     *
     * <p>Runs regardless of {@link #isActive()}: in RAW mode file contents
     * are committed verbatim by user choice, but free text is still scrubbed
     * as defense-in-depth — a commit message or Discord embed could embed a
     * secret the user never intended to publish, and scrubbing a line that
     * merely <em>looks</em> secret is harmless.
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
        redactions.incrementAndGet();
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
