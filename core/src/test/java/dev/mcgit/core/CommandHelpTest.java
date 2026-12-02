package dev.mcgit.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.yaml.snakeyaml.Yaml;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** Tests for {@link CommandHelp} and the command/error message keys. */
class CommandHelpTest {

    @TempDir
    Path dataDir;

    private static final McGitLogger QUIET = new McGitLogger() {
        public void debug(String m) { }
        public void info(String m) { }
        public void warn(String m) { }
        public void error(String m) { }
        public void error(String m, Throwable t) { }
    };

    private Messages load(String locale) throws Exception {
        LanguageManager lm = new LanguageManager(dataDir);
        lm.ensureDefaults(QUIET);
        return lm.load(locale, QUIET);
    }

    @Test
    void helpLinesAreLocalizedAndComplete() throws Exception {
        Messages en = load("en_us");
        List<String> lines = CommandHelp.lines(en);
        // header + (top-level minus help) + tree group expands to 3 lines
        int expected = 1 + (CommandHelp.TOP_LEVEL.size() - 1)
                + (CommandHelp.TREE_SUBCOMMANDS.size() - 1 + 1); // tree→header+children
        assertEquals(expected, lines.size());
        assertTrue(lines.get(0).contains("McGit"));
        for (String line : lines) {
            assertFalse(line.contains("help."), "unresolved key in: " + line);
            assertTrue(line.startsWith("&") || line.contains("/mcgit"),
                    "unexpected help line: " + line);
        }

        Messages ru = load("ru_ru");
        List<String> ruLines = CommandHelp.lines(ru);
        assertEquals(lines.size(), ruLines.size());
        assertNotEquals(lines.get(1), ruLines.get(1), "ru help should differ from en");
        assertTrue(ruLines.get(0).contains("команды"));
    }

    @Test
    void suggestFiltersByPrefixCaseInsensitively() {
        assertEquals(List.of("backup"), CommandRouter.suggest(new String[]{"b"}));
        assertEquals(List.of("status"), CommandRouter.suggest(new String[]{"STA"}));
        assertEquals(List.of("log", "last", "lang"),
                CommandRouter.suggest(new String[]{"l"}));
        assertEquals(CommandHelp.TOP_LEVEL, CommandRouter.suggest(new String[]{}));
        assertEquals(CommandHelp.TOP_LEVEL, CommandRouter.suggest(null));
        assertTrue(CommandRouter.suggest(new String[]{"zzz"}).isEmpty());
    }

    @Test
    void treeChildrenCompleteOnlyUnderTree() {
        assertEquals(CommandHelp.TREE_SUBCOMMANDS,
                CommandRouter.suggest(new String[]{"tree", ""}));
        assertEquals(List.of("tag"),
                CommandRouter.suggest(new String[]{"tree", "t"}));
        // "tag"/"restore" are NOT top-level completions (they live under tree).
        assertFalse(CommandRouter.suggest(new String[]{"t"})
                .contains("tag"));
        // Deeper args produce nothing.
        assertTrue(CommandRouter.suggest(new String[]{"tree", "tag", "x"})
                .isEmpty());
        assertTrue(CommandRouter.suggest(new String[]{"commit", "-m"})
                .isEmpty());
    }

    @Test
    void helpCoversEveryRoutableSubcommand() {
        // Every routed sub name must have a help.<name> key in both locales —
        // top-level names plus the tree children.
        List<String> names = new java.util.ArrayList<>(CommandHelp.TOP_LEVEL);
        names.addAll(CommandHelp.TREE_SUBCOMMANDS);
        for (String sub : names) {
            if (sub.equals("help")) {
                continue;
            }
            assertTrue(hasKey("en_us", "help." + sub), "en_us missing help." + sub);
            assertTrue(hasKey("ru_ru", "help." + sub), "ru_ru missing help." + sub);
            assertTrue(hasKey("tr_tr", "help." + sub), "tr_tr missing help." + sub);
            assertTrue(hasKey("es_es", "help." + sub), "es_es missing help." + sub);
        }
    }

    @Test
    void unknownSubcommandMessageSubstitutesAndPointsToHelp() throws Exception {
        Messages en = load("en_us");
        String msg = en.t("command.unknown-subcommand", "sub", "bogus");
        assertTrue(msg.contains("'bogus'"));
        assertTrue(msg.contains("/mcgit help"));
        assertFalse(msg.contains("{"), "unsubstituted placeholder: " + msg);

        Messages ru = load("ru_ru");
        String ruMsg = ru.t("command.unknown-subcommand", "sub", "bogus");
        assertTrue(ruMsg.contains("'bogus'"));
        assertTrue(ruMsg.contains("/mcgit help"));
    }

    @Test
    void commandUsageWallKeyIsGone() throws Exception {
        Messages en = load("en_us");
        // Unknown keys render as the key itself (Messages contract) — assert
        // the removed usage key no longer resolves to a real message.
        assertEquals("command.usage", en.t("command.usage"));
    }

    @Test
    void helpKeysExistInBundledResources() {
        for (String key : List.of("help.header", "help.backup", "help.commit",
                "help.status", "help.log", "help.last", "help.diff", "help.tree",
                "help.tag", "help.restore", "help.reload", "help.lang",
                "lang.usage", "lang.switched", "lang.unknown",
                "command.unknown-subcommand", "command.commit-usage")) {
            assertTrue(hasKey("en_us", key), "en_us missing " + key);
            assertTrue(hasKey("ru_ru", key), "ru_ru missing " + key);
            assertTrue(hasKey("tr_tr", key), "tr_tr missing " + key);
            assertTrue(hasKey("es_es", key), "es_es missing " + key);
        }
    }

    @SuppressWarnings("unchecked")
    private static boolean hasKey(String locale, String key) {
        String path = "/languages/" + locale + ".yml";
        try (InputStream in = CommandHelpTest.class.getResourceAsStream(path)) {
            if (in == null) {
                return false;
            }
            Object raw = new Yaml().load(in);
            return raw instanceof Map && ((Map<String, Object>) raw).containsKey(key);
        } catch (Exception e) {
            return false;
        }
    }
}
