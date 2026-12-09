package dev.mcgit.bungee;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

/**
 * Locks the BungeeCord/Waterfall plugin.yml descriptor. Bungee has no static
 * command declarations (commands register programmatically) and no permission
 * nodes in the descriptor — permissions are checked in code via
 * {@code CommandSender#hasPermission}.
 */
class PluginDescriptorTest {

    @Test
    @SuppressWarnings("unchecked")
    void pluginYmlBasics() throws Exception {
        Path source = Path.of("src/main/resources/plugin.yml");
        Map<String, Object> yml;
        try (InputStream in = Files.newInputStream(source)) {
            yml = new Yaml().load(in);
        }
        assertEquals("McGit", yml.get("name"));
        assertEquals("dev.mcgit.bungee.McGitBungeePlugin", yml.get("main"));
        assertEquals("${version}", yml.get("version"),
                "version must stay a processResources placeholder");
        assertNotNull(yml.get("author"));
        assertNotNull(yml.get("description"));
    }
}
