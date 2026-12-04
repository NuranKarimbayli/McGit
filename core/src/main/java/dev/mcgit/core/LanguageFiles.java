package dev.mcgit.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Filesystem helpers for the {@code /mcgit lang <locale>} command: listing
 * the locales available in {@code languages/}, matching user input against
 * them, and persisting the choice into {@code mcgit.yml} (or
 * {@code secrets.local.yml} when that file is the one defining
 * {@code language}).
 *
 * <p>All file edits are line-based so comments, ordering, and unrelated
 * keys survive untouched — the same guarantee the config loader gives
 * user-edited files.
 */
public final class LanguageFiles {

    private static final Pattern LOCALE_FILE = Pattern.compile("(?i).*\\.ya?ml$");
    private static final Pattern TOP_LEVEL_KEY =
            Pattern.compile("^language\\s*:(.*)$");
    private static final Pattern LANGUAGE_LINE =
            Pattern.compile("^(language\\s*:\\s*)(\"[^\"]*\"|'[^']*'|\\S*)\\s*(#.*)?$");

    private LanguageFiles() {
    }

    /**
     * Locale codes usable with {@link LanguageManager#load}: every
     * {@code *.yml} stem in {@code languagesDir}, normalized through
     * {@link LanguageManager#sanitize} and kept only when the normalized
     * {@code <code>.yml} file actually exists (so suggestions always match
     * what the loader can resolve). Falls back to the bundled locales when
     * the directory does not exist yet.
     */
    public static List<String> available(Path languagesDir) {
        if (languagesDir == null || !Files.isDirectory(languagesDir)) {
            return LanguageManager.bundledLocales();
        }
        List<String> out = new ArrayList<>();
        try (Stream<Path> stream = Files.list(languagesDir)) {
            for (Path p : (Iterable<Path>) stream::iterator) {
                String name = p.getFileName().toString();
                if (!LOCALE_FILE.matcher(name).matches()) {
                    continue;
                }
                String code = LanguageManager.sanitize(
                        name.replaceFirst("(?i)\\.ya?ml$", ""));
                if (Files.isRegularFile(languagesDir.resolve(code + ".yml"))
                        && !out.contains(code)) {
                    out.add(code);
                }
            }
        } catch (IOException e) {
            return LanguageManager.bundledLocales();
        }
        out.sort(String.CASE_INSENSITIVE_ORDER);
        return List.copyOf(out);
    }

    /**
     * Resolves user input (e.g. {@code "EN-us"}, {@code "tr_TR"}) to the
     * canonical locale code from {@code available}, or {@code null} when no
     * language file matches. Matching is case-insensitive and treats
     * {@code -}/{@code _} as equivalent.
     */
    public static String match(String input, Collection<String> available) {
        if (input == null || available == null) {
            return null;
        }
        String norm = input.trim().toLowerCase(Locale.ROOT).replace('-', '_');
        if (norm.isEmpty()) {
            return null;
        }
        for (String a : available) {
            if (a != null && a.trim().toLowerCase(Locale.ROOT).replace('-', '_').equals(norm)) {
                return a;
            }
        }
        return null;
    }

    /**
     * Writes {@code language: <locale>} into the file that effectively
     * controls the setting: {@code secrets.local.yml} when it exists and
     * already defines a top-level {@code language} key (it wins the config
     * merge), otherwise {@code mcgit.yml}. An existing top-level
     * {@code language} line is rewritten in place preserving any trailing
     * comment; when absent the key is appended as a new top-level entry.
     *
     * @return the file that was updated
     */
    public static Path updateLanguage(Path mcgitYml, Path secretsLocalYml,
                                      String locale) throws IOException {
        if (secretsLocalYml != null && Files.isRegularFile(secretsLocalYml)
                && hasTopLevelLanguage(secretsLocalYml)) {
            return rewriteLanguage(secretsLocalYml, locale);
        }
        return rewriteLanguage(mcgitYml, locale);
    }

    private static boolean hasTopLevelLanguage(Path file) throws IOException {
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            if (TOP_LEVEL_KEY.matcher(line).matches()) {
                return true;
            }
        }
        return false;
    }

    private static Path rewriteLanguage(Path file, String locale) throws IOException {
        if (!Files.isRegularFile(file)) {
            Path parent = file.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(file, "language: \"" + locale + "\"\n",
                    StandardCharsets.UTF_8);
            return file;
        }
        List<String> lines = new ArrayList<>(
                Files.readAllLines(file, StandardCharsets.UTF_8));
        boolean replaced = false;
        for (int i = 0; i < lines.size(); i++) {
            Matcher m = LANGUAGE_LINE.matcher(lines.get(i));
            if (m.matches()) {
                String comment = m.group(3) != null ? " " + m.group(3) : "";
                lines.set(i, m.group(1) + '"' + locale + '"' + comment);
                replaced = true;
                break;
            }
        }
        if (!replaced) {
            // New top-level key — column 0 keeps it outside any nested map,
            // so appending is safe regardless of the file's current tail.
            lines.add("language: \"" + locale + "\"");
        }
        Files.write(file, lines, StandardCharsets.UTF_8);
        return file;
    }
}
