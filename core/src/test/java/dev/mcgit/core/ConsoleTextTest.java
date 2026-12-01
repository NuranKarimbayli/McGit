package dev.mcgit.core;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** Tests for {@link ConsoleText#strip} — console-safe log output. */
class ConsoleTextTest {

    @Test
    void stripsSectionSignCodes() {
        assertEquals("There is a newer version",
                ConsoleText.strip("§eThere is a newer version§r"));
        assertEquals("plain", ConsoleText.strip("§apl§bai§rn"));
    }

    @Test
    void stripsAmpersandCodes() {
        assertEquals("warn text", ConsoleText.strip("&ewarn text&r"));
        assertEquals("XY", ConsoleText.strip("&aX&bY"));
    }

    @Test
    void preservesNonColorAmpersands() {
        assertEquals("AT&T rules & stuff", ConsoleText.strip("AT&T rules & stuff"));
        assertEquals("100% & more", ConsoleText.strip("100% & more"));
    }

    @Test
    void handlesNullAndPlainText() {
        assertEquals("", ConsoleText.strip(null));
        assertEquals("", ConsoleText.strip(""));
        assertEquals("no codes here", ConsoleText.strip("no codes here"));
        // Trailing lone marker is kept (no code letter follows).
        assertEquals("end§", ConsoleText.strip("end§"));
        assertEquals("end&", ConsoleText.strip("end&"));
    }

    @Test
    void bytesFormatsHumanReadableSizes() {
        assertEquals("0 B", ConsoleText.bytes(0));
        assertEquals("512 B", ConsoleText.bytes(512));
        assertEquals("1.0 KB", ConsoleText.bytes(1024));
        assertEquals("12.4 MB", ConsoleText.bytes(13_000_000));
        assertEquals("1.2 GB", ConsoleText.bytes(1_300_000_000));
        assertEquals("?", ConsoleText.bytes(-1));
    }
}
