package dev.mcgit.velocity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.velocitypowered.api.plugin.Plugin;
import com.velocitypowered.api.plugin.annotation.DataDirectory;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

/**
 * Locks the Velocity plugin descriptor and the {@code @Plugin} annotation to
 * the contract the proxy relies on. The annotation's {@code version} literal
 * is compile-time (AGENTS.md: bump by hand) — this test fails the build if it
 * drifts from the version injected into velocity-plugin.json.
 */
class PluginDescriptorTest {

    @Test
    @SuppressWarnings("unchecked")
    void velocityPluginJsonBasics() throws Exception {
        // Read the SOURCE descriptor so the ${version} placeholder contract
        // is checked (the processed resource has it expanded).
        Path source = Path.of("src/main/resources/velocity-plugin.json");
        Map<String, Object> json;
        try (InputStream in = Files.newInputStream(source)) {
            json = new Yaml().load(in);
        }
        assertEquals("mcgit", json.get("id"));
        assertEquals("McGit", json.get("name"));
        assertEquals("${version}", json.get("version"),
                "version must stay a processResources placeholder");
        assertEquals("dev.mcgit.velocity.McGitVelocityPlugin", json.get("main"));
        assertEquals("https://github.com/NuranKarimbayli/McGit", json.get("url"));
        List<String> authors = (List<String>) json.get("authors");
        assertNotNull(authors);
        assertTrue(authors.contains("Nuran"));
    }

    @Test
    void pluginAnnotationMatchesDescriptor() throws Exception {
        Plugin ann = McGitVelocityPlugin.class.getAnnotation(Plugin.class);
        assertNotNull(ann, "@Plugin annotation missing on McGitVelocityPlugin");
        assertEquals("mcgit", ann.id());
        assertEquals("McGit", ann.name());
        assertNotNull(ann.description());
        assertFalse(ann.description().isBlank());

        // The annotation version is a hand-maintained literal; the
        // descriptor's version is expanded from project.version at build
        // time. They must agree or the proxy reports a stale version.
        String descriptorVersion;
        try (InputStream in = McGitVelocityPlugin.class.getClassLoader()
                .getResourceAsStream("velocity-plugin.json")) {
            assertNotNull(in, "processed velocity-plugin.json not on classpath");
            Map<String, Object> json = new Yaml().load(in);
            descriptorVersion = String.valueOf(json.get("version"));
        }
        assertEquals(descriptorVersion, ann.version(),
                "@Plugin(version) literal drifted from project.version — "
                        + "bump it in McGitVelocityPlugin.java");
    }

    @Test
    void dataDirectoryAnnotationPresent() throws Exception {
        // The plugin relies on @DataDirectory injection for its config dir;
        // losing the annotation would silently break config loading.
        // Velocity injects it as a constructor parameter.
        for (java.lang.reflect.Constructor<?> c
                : McGitVelocityPlugin.class.getDeclaredConstructors()) {
            for (java.lang.annotation.Annotation[] paramAnns : c.getParameterAnnotations()) {
                for (java.lang.annotation.Annotation a : paramAnns) {
                    if (a.annotationType() == DataDirectory.class) {
                        return;
                    }
                }
            }
        }
        org.junit.jupiter.api.Assertions.fail("@DataDirectory injection point missing");
    }
}
