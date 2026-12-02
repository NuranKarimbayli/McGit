package dev.mcgit.core;

import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Loads McGit's UI language files from {@code <dataDir>/languages/}.
 *
 * <p>Resolution order (later layers win):
 * <ol>
 *   <li>bundled {@code languages/en_us.yml} resource (always present)</li>
 *   <li>{@code languages/en_us.yml} in the data folder (user-editable)</li>
 *   <li>{@code languages/<locale>.yml} in the data folder (custom locale)</li>
 * </ol>
 *
 * <p>{@link #ensureDefaults} extracts the bundled {@code en_us.yml},
 * {@code ru_ru.yml}, {@code tr_tr.yml} and {@code es_es.yml} into the data
 * folder on first run without overwriting existing files, so user edits
 * survive plugin updates.
 */
public final class LanguageManager {

    public static final String DEFAULT_LOCALE = "en_us";
    private static final String RESOURCE_DIR = "/languages/";
    private static final List<String> BUNDLED =
            List.of("en_us.yml", "ru_ru.yml", "tr_tr.yml", "es_es.yml");

    /** Locale codes of the bundled language files (without {@code .yml}). */
    public static List<String> bundledLocales() {
        return BUNDLED.stream()
                .map(n -> n.substring(0, n.length() - ".yml".length()))
                .toList();
    }

    private final Path languagesDir;

    public LanguageManager(Path pluginDataDir) {
        this.languagesDir = pluginDataDir.resolve("languages");
    }

    public Path dir() {
        return languagesDir;
    }

    /** Creates {@code languages/} and extracts bundled defaults if absent. */
    public void ensureDefaults(McGitLogger log) throws IOException {
        Files.createDirectories(languagesDir);
        for (String name : BUNDLED) {
            Path target = languagesDir.resolve(name);
            if (Files.notExists(target)) {
                try (InputStream in = LanguageManager.class
                        .getResourceAsStream(RESOURCE_DIR + name)) {
                    if (in != null) {
                        Files.copy(in, target);
                        log.info("Created languages/" + name);
                    }
                }
            }
        }
    }

    /**
     * Loads the message table for {@code locale} (e.g. {@code "en_us"},
     * {@code "ru_ru"}, or any custom {@code <locale>.yml} the user added).
     * Missing keys fall back through the layers above; a custom file that
     * lacks keys present in en_us produces a one-line warning.
     */
    public Messages load(String locale, McGitLogger log) {
        String safe = sanitize(locale);
        Map<String, String> table = new LinkedHashMap<>();

        // Layer 1+2: English baseline — bundled resource, then user-edited file.
        loadResource(RESOURCE_DIR + DEFAULT_LOCALE + ".yml", table, log);
        loadFile(languagesDir.resolve(DEFAULT_LOCALE + ".yml"), table, log);

        // Layer 3: the requested locale (skipped for en_us itself).
        if (!DEFAULT_LOCALE.equals(safe)) {
            Path custom = languagesDir.resolve(safe + ".yml");
            Map<String, String> customMap = new LinkedHashMap<>();
            if (Files.isRegularFile(custom)) {
                loadFileInto(custom, customMap, log);
                List<String> missing = table.keySet().stream()
                        .filter(k -> !customMap.containsKey(k))
                        .collect(Collectors.toList());
                if (!missing.isEmpty()) {
                    String shown = missing.stream().limit(10)
                            .collect(Collectors.joining(", "));
                    log.warn("Language '" + safe + "' is missing " + missing.size()
                            + " key(s)" + (missing.size() > 10 ? " (showing 10)" : "")
                            + ": " + shown + " — falling back to en_us.");
                }
                table.putAll(customMap);
            } else {
                log.warn("Language file languages/" + safe + ".yml not found"
                        + " — falling back to en_us.");
            }
        }
        return Messages.of(Map.copyOf(table));
    }

    /** Allows only safe locale filenames — no path traversal. */
    static String sanitize(String locale) {
        if (locale == null) {
            return DEFAULT_LOCALE;
        }
        String s = locale.trim().toLowerCase(Locale.ROOT).replace('-', '_');
        return s.matches("[a-z0-9_]{1,32}") ? s : DEFAULT_LOCALE;
    }

    private void loadResource(String name, Map<String, String> into, McGitLogger log) {
        try (InputStream in = LanguageManager.class.getResourceAsStream(name)) {
            if (in != null) {
                loadYaml(in, into);
            }
        } catch (Exception e) {
            log.warn("Failed to read bundled " + name + ": " + e.getMessage());
        }
    }

    private void loadFile(Path file, Map<String, String> into, McGitLogger log) {
        if (!Files.isRegularFile(file)) {
            return;
        }
        try (InputStream in = Files.newInputStream(file)) {
            loadYaml(in, into);
        } catch (Exception e) {
            log.warn("Failed to parse " + file.getFileName() + " ("
                    + e.getMessage() + ") — ignoring that file.");
        }
    }

    private void loadFileInto(Path file, Map<String, String> into, McGitLogger log) {
        loadFile(file, into, log);
    }

    @SuppressWarnings("unchecked")
    private static void loadYaml(InputStream in, Map<String, String> into) {
        Object raw = new Yaml().load(in);
        if (!(raw instanceof Map)) {
            return;
        }
        for (Map.Entry<?, ?> e : ((Map<?, ?>) raw).entrySet()) {
            if (e.getKey() != null && e.getValue() != null) {
                into.put(String.valueOf(e.getKey()), String.valueOf(e.getValue()));
            }
        }
    }
}
