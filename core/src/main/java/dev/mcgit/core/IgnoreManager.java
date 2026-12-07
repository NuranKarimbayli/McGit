package dev.mcgit.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Generates and maintains the {@code .gitignore} at the repository root.
 *
 * <p>Managed patterns live between {@value #BEGIN_MARKER} and
 * {@value #END_MARKER} so user content elsewhere in the file is preserved.
 * On first run the managed block is appended; afterwards it is rewritten
 * in place whenever the effective pattern set changes.
 */
public final class IgnoreManager {

    public static final String BEGIN_MARKER = "# >>> mcgit managed >>>";
    public static final String END_MARKER = "# <<< mcgit managed <<<";

    private IgnoreManager() {
    }

    public static Path gitignorePath(Path repoRoot) {
        return repoRoot.resolve(".gitignore");
    }

    /** The full set of patterns McGit wants ignored for the given config. */
    public static List<String> managedPatterns(McGitConfig config) {
        List<String> patterns = new ArrayList<>();
        if (!config.trackWorlds) {
            patterns.add("world*/");
        }
        // Server-runtime artifacts: binaries and dependency caches that are
        // re-downloaded on every start and would bloat the repo massively.
        patterns.add("/*.jar");          // paper.jar / server.jar / velocity.jar at root
        patterns.add("libraries/");      // Paper/Spigot downloaded dependency jars
        patterns.add("versions/");       // versioned server jars
        patterns.add(".paper/");         // Paper runtime internals
        patterns.add("forwarding.secret"); // Velocity forwarding secret — credentials!
        patterns.add("logs/");
        patterns.add("backups/");       // /mcgit restore staging dirs — never committed
        patterns.add("cache/");
        patterns.add("crash-reports/");
        patterns.add("*.log");
        patterns.add("session.lock");
        patterns.add("*.lck");          // JUL lock files (proxy.log.0.lck) — held open while running
        addTokenPattern(patterns, config.tokenFile);
        patterns.add("config.local.yml");
        patterns.add("secrets.local.yml"); // local config overlay — may hold tokens/secrets
        if (!config.trackPluginJars) {
            // Matches plugin/*.jar at any depth, including plugins/x.jar itself
            // (gitignore '**/' matches zero or more directories).
            patterns.add("plugins/**/*.jar");
        }
        patterns.addAll(config.extraIgnorePatterns);
        return patterns;
    }

    /**
     * Adds the configured token file as an ignore pattern, but only when it is
     * a sane repo-relative path — absolute paths, Windows paths and {@code ..}
     * traversal would produce meaningless (or dangerous) gitignore entries.
     */
    private static void addTokenPattern(List<String> patterns, String tokenFile) {
        if (tokenFile == null || tokenFile.isBlank()
                || tokenFile.startsWith("/") || tokenFile.startsWith("\\")
                || tokenFile.contains("..") || tokenFile.contains("\\")) {
            return;
        }
        patterns.add(tokenFile);
        // The token file is also auto-created inside the plugin data dir
        // (plugins/McGit/ on Bukkit/Bungee, plugins/mcgit/ on Velocity) —
        // '**/' covers it at any depth so it can never be staged, even when
        // plugins/ is committed or secrets.mode is raw.
        patterns.add("**/" + tokenFile);
    }

    /**
     * Ensures {@code .gitignore} exists and its managed block reflects the
     * current config. Writes only when content actually changes.
     *
     * @return true if the file was created or modified
     */
    public static boolean ensure(Path repoRoot, McGitConfig config) throws IOException {
        Path gitignore = gitignorePath(repoRoot);
        String existing = Files.exists(gitignore)
                ? Files.readString(gitignore, StandardCharsets.UTF_8)
                : "";

        String block = renderBlock(managedPatterns(config));
        String updated;

        int begin = existing.indexOf(BEGIN_MARKER);
        int end = existing.indexOf(END_MARKER);
        if (begin >= 0 && end > begin) {
            // Replace the managed section, keep everything outside it.
            // Tail starts after the end marker's whole line so the marker's
            // trailing newline isn't duplicated on every rewrite.
            String head = existing.substring(0, begin);
            int tailStart = existing.indexOf('\n', end + END_MARKER.length());
            String tail = tailStart < 0 ? "" : existing.substring(tailStart + 1);
            if (!head.endsWith("\n") && !head.isEmpty()) {
                head += "\n";
            }
            updated = head + block + tail;
        } else {
            // No managed section: preserve user content, append ours.
            String sep = existing.isEmpty() || existing.endsWith("\n") ? "" : "\n";
            updated = existing + sep + "\n" + block;
        }

        // Normalize: ensure file ends with a newline.
        if (!updated.endsWith("\n")) {
            updated += "\n";
        }

        if (updated.equals(existing)) {
            return false;
        }
        Files.writeString(gitignore, updated, StandardCharsets.UTF_8);
        return true;
    }

    private static String renderBlock(List<String> patterns) {
        StringBuilder sb = new StringBuilder();
        sb.append(BEGIN_MARKER).append('\n');
        sb.append("# Generated by McGit — edit 'ignore' section of mcgit.yml, not this block.\n");
        for (String p : patterns) {
            sb.append(p).append('\n');
        }
        sb.append(END_MARKER).append('\n');
        return sb.toString();
    }
}
