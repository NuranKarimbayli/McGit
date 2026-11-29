package dev.mcgit.core;

import java.nio.file.Path;

/**
 * Resolves the server/proxy root directory from a plugin's data directory.
 *
 * <p>Data directories look like {@code <root>/plugins/<PluginName>}, so the
 * root is two levels up. The path is first made absolute because some server
 * implementations hand out relative data-folder paths (e.g. {@code plugins/McGit});
 * on those, naive {@code getParent().getParent()} returns null.
 */
public final class McGitPaths {

    private McGitPaths() {
    }

    /**
     * Returns the directory two levels above {@code dataDirectory}
     * ({@code plugins/<name>} → server root). Falls back to the data
     * directory itself in degenerate layouts rather than returning null.
     */
    public static Path serverRoot(Path dataDirectory) {
        Path dir = dataDirectory.toAbsolutePath().normalize();
        Path pluginsDir = dir.getParent();
        Path root = pluginsDir != null ? pluginsDir.getParent() : null;
        return root != null ? root : dir;
    }
}
