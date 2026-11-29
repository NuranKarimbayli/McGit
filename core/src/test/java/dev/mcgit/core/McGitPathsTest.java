package dev.mcgit.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

class McGitPathsTest {

    @TempDir
    Path tempDir;

    @Test
    void resolvesServerRootFromPluginDataDir() {
        Path dataDir = tempDir.resolve("plugins").resolve("McGit");
        assertEquals(tempDir, McGitPaths.serverRoot(dataDir));
    }

    @Test
    void resolvesRelativeDataDirAgainstCwd() {
        // Simulates servers that hand out "plugins/McGit" (relative). The
        // result must be absolute and never null — the old code returned
        // null here because getParent().getParent() walked off the path.
        Path result = McGitPaths.serverRoot(Path.of("plugins").resolve("McGit"));
        assertNotNull(result);
        assertEquals(result, result.toAbsolutePath().normalize());
    }

    @Test
    void fallsBackToDataDirInDegenerateLayout() {
        // A data dir directly at the filesystem root has no grandparent;
        // the resolver must not return null.
        Path root = tempDir.toAbsolutePath().getRoot();
        Path dataDir = root.resolve("McGit");
        Path result = McGitPaths.serverRoot(dataDir);
        assertNotNull(result);
    }
}
