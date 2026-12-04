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
    void redactionCountTracksMaskedValues() {
        SecretsScrubber s = scrubber(McGitConfig.SecretsMode.STRICT);
        assertEquals(0, s.redactionCount());
        s.scrubLine("password: hunter2");
        s.scrubLine("token: abc123secret");
        assertEquals(2, s.redactionCount());
        s.resetRedactionCount();
        assertEquals(0, s.redactionCount());
        // File-level scrub() is mode-gated: RAW commits verbatim → no count.
        SecretsScrubber raw = scrubber(McGitConfig.SecretsMode.RAW);
        raw.scrub("bukkit.yml", "password: hunter2\n".getBytes());
        assertEquals(0, raw.redactionCount());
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

    @Test
    void redactsPemPrivateKeyBlock() {
        SecretsScrubber s = scrubber(McGitConfig.SecretsMode.STRICT);
        String pem = "-----BEGIN RSA PRIVATE KEY-----\n"
                + "MIIEowIBAAKCAQEA7fakebase64\n"
                + "morebase64==\n"
                + "-----END RSA PRIVATE KEY-----\n";
        String out = new String(s.scrub("plugins/SomePlugin/server.key",
                pem.getBytes()));
        assertTrue(out.contains("-----BEGIN RSA PRIVATE KEY-----"));
        assertTrue(out.contains("********"));
        assertTrue(out.contains("-----END RSA PRIVATE KEY-----"));
        assertFalse(out.contains("MIIEowIBAAKCAQEA7fakebase64"),
                "private key material must not survive scrubbing");
    }

    @Test
    void leavesPemCertificateUntouched() {
        SecretsScrubber s = scrubber(McGitConfig.SecretsMode.STRICT);
        // CERTIFICATE armor is public material — the PRIVATE KEY pattern
        // must not match it.
        byte[] cert = ("-----BEGIN CERTIFICATE-----\n"
                + "MIIBfakecertdata\n"
                + "-----END CERTIFICATE-----\n").getBytes();
        assertSame(cert, s.scrub("ca.pem", cert));
    }

    @Test
    void redactsBareSecretFile() {
        SecretsScrubber s = scrubber(McGitConfig.SecretsMode.STRICT);
        byte[] in = "ghp_abcdefghijklmnopqrstuvwxyz123456".getBytes();
        assertEquals("********\n",
                new String(s.scrub("plugins/SomePlugin/api.key", in)));
    }

    @Test
    void multiLineKeyFilePassesThroughButIsFlaggedAsContainer() {
        SecretsScrubber s = scrubber(McGitConfig.SecretsMode.STRICT);
        byte[] in = "line-one-token-material\nline-two-token-material\n".getBytes();
        // Multi-line content is not a bare secret and has no key:value
        // lines — it passes through, but isSecretContainer lets the caller
        // warn that it was committed unscrubbed.
        assertSame(in, s.scrub("keystore.key", in));
        assertTrue(s.isSecretContainer("keystore.key"));
        assertTrue(s.isSecretContainer("dir/nested/token.txt.secret"));
        assertFalse(s.isSecretContainer("server.properties"));
        assertFalse(s.isSecretContainer(".env"));
        assertFalse(s.isSecretContainer("noextension"));
    }

    @Test
    void envFileIsNotTreatedAsBareSecret() {
        SecretsScrubber s = scrubber(McGitConfig.SecretsMode.STRICT);
        // .env is structured KEY=value data — a bare-token rule would nuke
        // legitimate single-variable files, so it stays line-based only.
        byte[] in = "FOO=bar\n".getBytes();
        assertSame(in, s.scrub(".env", in));
    }

    @Test
    void bareSecretBoundsAndNonContainerExtensions() {
        SecretsScrubber s = scrubber(McGitConfig.SecretsMode.STRICT);
        // Too short to be a plausible credential.
        byte[] tiny = "tiny".getBytes();
        assertSame(tiny, s.scrub("a.key", tiny));
        // .txt is scrub-eligible but not a secret container — a lone token
        // line is left alone.
        byte[] token = "just-a-token-no-separators".getBytes();
        assertSame(token, s.scrub("notes.txt", token));
    }
}
