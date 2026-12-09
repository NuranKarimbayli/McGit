package dev.mcgit.bukkit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;
import dev.mcgit.core.McGitPermissions;

/**
 * Locks the Bukkit plugin.yml descriptor to the contract the code relies on:
 * command tree, permission nodes, Folia support, and — critically — the
 * absence of a static permission on the {@code mcgit} command (the base gate
 * lives in code so {@code mcgit.admin} satisfies {@code mcgit.use}).
 */
class PluginDescriptorTest {

    @SuppressWarnings("unchecked")
    private static Map<String, Object> pluginYml() throws Exception {
        Path source = Path.of("src/main/resources/plugin.yml");
        try (InputStream in = Files.newInputStream(source)) {
            return new Yaml().load(in);
        }
    }

    @Test
    void descriptorBasics() throws Exception {
        Map<String, Object> yml = pluginYml();
        assertEquals("McGit", yml.get("name"));
        assertEquals("dev.mcgit.bukkit.McGitBukkitPlugin", yml.get("main"));
        assertEquals("${version}", yml.get("version"),
                "version must stay a processResources placeholder");
        assertEquals("1.20", yml.get("api-version"));
        assertEquals(Boolean.TRUE, yml.get("folia-supported"));
    }

    @Test
    void mcgitCommandHasNoStaticPermission() throws Exception {
        Map<String, Object> yml = pluginYml();
        Map<String, Object> commands =
                (Map<String, Object>) yml.get("commands");
        assertNotNull(commands);
        Map<String, Object> mcgit =
                (Map<String, Object>) commands.get("mcgit");
        assertNotNull(mcgit, "plugin.yml must declare the mcgit command");
        // Regression lock: a static permission here would let mcgit.admin
        // fail the base mcgit.use check (admin implies all nodes in code).
        assertNull(mcgit.get("permission"),
                "mcgit command must not declare a static permission");
    }

    @Test
    @SuppressWarnings("unchecked")
    void permissionNodesMatchCoreConstants() throws Exception {
        Map<String, Object> yml = pluginYml();
        Map<String, Object> perms =
                (Map<String, Object>) yml.get("permissions");
        assertNotNull(perms);

        Set<String> expected = new HashSet<>();
        for (Field f : McGitPermissions.class.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers())
                    && f.getType() == String.class
                    && f.get(null) instanceof String s
                    && s.startsWith("mcgit.")) {
                expected.add(s);
            }
        }
        assertTrue(expected.size() >= 12,
                "expected to discover the mcgit.* node constants, got " + expected);
        for (String node : expected) {
            assertTrue(perms.containsKey(node),
                    "plugin.yml missing permission node " + node);
            Map<String, Object> def =
                    (Map<String, Object>) perms.get(node);
            assertEquals("op", def.get("default"),
                    node + " should default to op");
        }
        // No stray nodes beyond the core set.
        for (Object key : perms.keySet()) {
            assertTrue(expected.contains(key),
                    "plugin.yml declares unknown permission " + key);
        }
    }

    @Test
    void aliasesAreNotHardcodedInDescriptor() throws Exception {
        // Aliases live in mcgit.yml (commands.aliases) and are registered
        // reflectively — the descriptor must not pin them.
        Map<String, Object> yml = pluginYml();
        Map<String, Object> commands =
                (Map<String, Object>) yml.get("commands");
        assertEquals(1, commands.size(),
                "only the mcgit command may be statically declared");
        assertFalse(commands.containsKey("git"));
        assertFalse(commands.containsKey("mg"));
    }
}
