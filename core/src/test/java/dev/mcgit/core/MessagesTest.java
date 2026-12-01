package dev.mcgit.core;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** Placeholder substitution edge cases for {@link Messages#t}. */
class MessagesTest {

    private static Messages messages() {
        return Messages.of(Map.of(
                "greet", "Hello {name}, you have {count} items",
                "raw", "no placeholders"));
    }

    @Test
    void substitutesPlaceholders() {
        Messages m = messages();
        assertEquals("Hello bob, you have 3 items",
                m.t("greet", "name", "bob", "count", "3"));
    }

    @Test
    void nullPlaceholderRendersEmptyInsteadOfThrowing() {
        Messages m = messages();
        // String.replace would NPE on a null replacement — must not happen.
        assertEquals("Hello , you have  items",
                m.t("greet", "name", null, "count", null));
    }

    @Test
    void missingKeyFallsBackToKeyItself() {
        assertEquals("no.such.key", messages().t("no.such.key"));
    }
}
