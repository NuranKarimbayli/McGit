package dev.mcgit.core;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SecretsScrubberTest {

    private SecretsScrubber scrubber(McGitConfig.SecretsMode mode) {
        return new SecretsScrubber(McGitConfig.builder().secretsMode(mode).build());
    }

    @Test
    void redactsYamlPassword() {
        SecretsScrubber s = scrubber(McGitConfig.SecretsMode.STRICT);
        String line = "    db-password: hunter2";
        assertEquals("    db-password: ********", s.scrubLine(line));
    }

    @Test
    void redactsPropertiesAssignment() {
        SecretsScrubber s = scrubber(McGitConfig.SecretsMode.STRICT);
        assertEquals("rcon.password=********", s.scrubLine("rcon.password=s3cret"));
    }

    @Test
    void redactsJsonQuotedValueAndKeepsComma() {
        SecretsScrubber s = scrubber(McGitConfig.SecretsMode.STRICT);
        String line = "  \"api_token\": \"abc123\",";
        assertEquals("  \"api_token\": \"********\",", s.scrubLine(line));
    }

    @Test
    void preservesTrailingComment() {
        SecretsScrubber s = scrubber(McGitConfig.SecretsMode.STRICT);
        String line = "token: hunter2 # rotate monthly";
        assertEquals("token: ******** # rotate monthly", s.scrubLine(line));
    }

    @Test
    void leavesNonSecretKeysAlone() {
        SecretsScrubber s = scrubber(McGitConfig.SecretsMode.STRICT);
        assertEquals("server-port: 25565", s.scrubLine("server-port: 25565"));
        assertEquals("monkey: business", s.scrubLine("monkey: business"));
        assertEquals("# password: hunter2", s.scrubLine("# password: hunter2"));
    }

    @Test
    void rawModeIsInert() {
        SecretsScrubber s = scrubber(McGitConfig.SecretsMode.RAW);
        assertFalse(s.isActive());
        assertFalse(s.appliesTo("server.properties"));
        byte[] content = "password: hunter2".getBytes();
        assertSame(content, s.scrub("server.properties", content));
    }

    @Test
    void ignoresBinaryAndUnknownExtensions() {
        SecretsScrubber s = scrubber(McGitConfig.SecretsMode.STRICT);
        assertFalse(s.appliesTo("level.dat"));
        assertFalse(s.appliesTo("plugin.jar"));
        assertTrue(s.appliesTo("bukkit.yml"));
        assertTrue(s.appliesTo("server.properties"));
    }

    @Test
    void scrubsWholeFile() {
        SecretsScrubber s = scrubber(McGitConfig.SecretsMode.STRICT);
        byte[] in = "motd: Hello\npassword: hunter2\nport: 25565\n".getBytes();
        String out = new String(s.scrub("bukkit.yml", in));
        assertTrue(out.contains("password: ********"));
        assertTrue(out.contains("motd: Hello"));
        assertTrue(out.contains("port: 25565"));
    }

    @Test
    void emptySecretValueUntouched() {
        SecretsScrubber s = scrubber(McGitConfig.SecretsMode.STRICT);
        assertEquals("password:", s.scrubLine("password:"));
    }

    @Test
    void preservesSingleQuotedValue() {
        SecretsScrubber s = scrubber(McGitConfig.SecretsMode.STRICT);
        assertEquals("password: '********'", s.scrubLine("password: 'hunter2'"));
    }

    @Test
    void slashSlashCommentPreservedButUrlNotTruncated() {
        SecretsScrubber s = scrubber(McGitConfig.SecretsMode.STRICT);
        // '//' after whitespace is a comment; '//' inside https:// is not.
        assertEquals("webhook: ******** // rotate monthly",
                s.scrubLine("webhook: https://discord.com/api/webhooks/123 // rotate monthly"));
    }

    @Test
    void binaryContentPassedThroughUntouched() {
        SecretsScrubber s = scrubber(McGitConfig.SecretsMode.STRICT);
        byte[] bin = new byte[]{'p', 'a', 's', 's', 0, 'w', 'o', 'r', 'd'};
        assertSame(bin, s.scrub("notes.txt", bin));
    }

    @Test
    void nonUtf8ContentPassedThroughUntouched() {
        SecretsScrubber s = scrubber(McGitConfig.SecretsMode.STRICT);
        // 0xFF 0xFE is a UTF-16 BOM — invalid as strict UTF-8.
        byte[] utf16 = new byte[]{(byte) 0xFF, (byte) 0xFE, 'p', 0, 'w', 0};
        assertSame(utf16, s.scrub("config.yml", utf16));
    }

    @Test
    void secretAdjacentExtensionsAreScrubbed() {
        SecretsScrubber s = scrubber(McGitConfig.SecretsMode.STRICT);
        assertTrue(s.appliesTo(".env"));
        assertTrue(s.appliesTo("forwarding.secret"));
        assertTrue(s.appliesTo("server.key"));
    }
}
