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
        assertEquals(CommandHelp.SUBCOMMANDS.size(), lines.size()); // header + subs minus help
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
        assertEquals(List.of("backup"), CommandHelp.suggest("b"));
        assertEquals(List.of("status"), CommandHelp.suggest("STA"));
        assertEquals(List.of("log", "last"), CommandHelp.suggest("l"));
        assertEquals(CommandHelp.SUBCOMMANDS, CommandHelp.suggest(""));
        assertEquals(CommandHelp.SUBCOMMANDS, CommandHelp.suggest(null));
        assertTrue(CommandHelp.suggest("zzz").isEmpty());
    }

    @Test
    void suggestCoversEverySubcommand() {
        // Every subcommand must be completable — including via aliases, since
        // all adapters share this exact method.
        for (String sub : CommandHelp.SUBCOMMANDS) {
            assertTrue(CommandHelp.suggest(sub).contains(sub),
                    "cannot complete " + sub);
        }
    }

    @Test
    void helpCoversEverySubcommandExceptHelpItself() {
        // CommandHelp skips the literal "help" entry; every other subcommand
        // must have a help.<name> key in both bundled locales.
        for (String sub : CommandHelp.SUBCOMMANDS) {
            if (sub.equals("help")) {
                continue;
            }
            assertTrue(hasKey("en_us", "help." + sub), "en_us missing help." + sub);
            assertTrue(hasKey("ru_ru", "help." + sub), "ru_ru missing help." + sub);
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
        for (String key : List.of("help.header", "help.backup", "help.status",
                "help.log", "help.last", "help.diff", "help.reload",
                "command.unknown-subcommand")) {
            assertTrue(hasKey("en_us", key), "en_us missing " + key);
            assertTrue(hasKey("ru_ru", key), "ru_ru missing " + key);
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
