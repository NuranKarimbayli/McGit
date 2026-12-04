package dev.mcgit.core;

import java.util.List;

/**
 * Snapshot of paths ignored by {@code .gitignore} / {@code .git/info/exclude}
 * for {@code /mcgit ignores}. Ignored directories are reported once with a
 * trailing {@code /} and are not descended into, so {@code world/} or
 * {@code logs/} cost a single entry regardless of their contents.
 *
 * @param gitInitialized false when the server root has no {@code .git} yet
 * @param hasRules       false when no ignore files exist at all
 * @param entries        matched paths, {@code /}-separated, sorted
 */
public record IgnoreReport(boolean gitInitialized, boolean hasRules,
                           List<String> entries) {

    public static IgnoreReport empty() {
        return new IgnoreReport(false, false, List.of());
    }
}
