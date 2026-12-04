package dev.mcgit.core;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** Tests for {@link CommitTemplate} placeholder rendering. */
class CommitTemplateTest {

    private static final EnvSnapshot BUKKIT =
            new EnvSnapshot("mc-host-01", 3, "bukkit");
    private static final EnvSnapshot PROXY =
            new EnvSnapshot("proxy-01", null, "velocity");

    @Test
    void substitutesAllPlaceholders() {
        String out = CommitTemplate.render(
                "{branch}|{hostname}|{server}|{worlds-count}|{platform}|{date}|{time}",
                "servers/survival", BUKKIT);
        assertTrue(out.startsWith("servers/survival|mc-host-01|mc-host-01|3|bukkit|"), out);
        assertTrue(out.matches(".*\\d{4}-\\d{2}-\\d{2}\\|\\d{2}:\\d{2}:\\d{2}"), out);
    }

    @Test
    void timestampPlaceholdersUseCommitTime() {
        String out = CommitTemplate.render("{timestamp}", "b", BUKKIT);
        assertTrue(out.matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}"), out);
    }

    @Test
    void proxyRendersWorldsCountAsNA() {
        String out = CommitTemplate.render("w={worlds-count}", "servers/proxy", PROXY);
        assertEquals("w=n/a", out);
    }

    @Test
    void nullBlankAndEmptyTemplateFallBackToDefault() {
        for (String tpl : new String[] {null, "", "   "}) {
            String out = CommitTemplate.render(tpl, "servers/x", BUKKIT);
            assertTrue(out.startsWith("mcgit backup "), "template=" + tpl + " → " + out);
            assertTrue(out.matches("mcgit backup \\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}"), out);
        }
    }

    @Test
    void unknownPlaceholdersAreLeftUntouched() {
        String out = CommitTemplate.render("{branch} {bogus} {world}", "b1", BUKKIT);
        assertEquals("b1 {bogus} {world}", out);
    }

    @Test
    void controlCharactersAreStrippedFromValues() {
        EnvSnapshot evil = new EnvSnapshot("bad\nhost\r\nname", 1, "bukkit");
        String out = CommitTemplate.render("{hostname}|{branch}", "a\nb", evil);
        assertEquals("badhostname|ab", out);
        assertFalse(out.contains("\n") || out.contains("\r"));
    }

    @Test
    void nullEnvAndNullBranchAreSafe() {
        String out = CommitTemplate.render("{hostname}|{worlds-count}|{platform}|{branch}",
                null, null);
        assertEquals("unknown|n/a|unknown|", out);
    }

    @Test
    void localHostnameNeverThrows() {
        // Whatever the test machine resolves to, the contract is non-null.
        assertNotNull(EnvSnapshot.localHostname());
    }
}
