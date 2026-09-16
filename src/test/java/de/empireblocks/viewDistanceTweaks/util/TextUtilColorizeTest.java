package de.empireblocks.viewDistanceTweaks.util;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An ampersand that is not a colour code has to survive as an ampersand.
 *
 * colorize() replaced every one of them, so a word written with "&" lost it and left a
 * section sign the client cannot resolve. That is invisible to every other test here:
 * the messages parity tests compare the raw strings before colourising, and an unresolved
 * section sign is not an error at runtime, so it reached the shipped help text and stayed.
 */
class TextUtilColorizeTest {

    @Test
    @DisplayName("a colour code is translated")
    void codeIsTranslated() {
        assertEquals("§agreen §cred §7grey", TextUtil.colorize("&agreen &cred &7grey"));
        assertEquals("§K§L§R", TextUtil.colorize("&K&L&R"), "codes are case insensitive");
    }

    @Test
    @DisplayName("an ampersand used as a word is left alone")
    void plainAmpersandSurvives() {
        assertEquals("Show MSPT, TPS & variance", TextUtil.colorize("Show MSPT, TPS & variance"));
        assertEquals("Dynamic view & simulation distance",
                TextUtil.colorize("Dynamic view & simulation distance"));
    }

    /**
     * The limit of the convention, not a defect: "d" is light purple, and codes are case
     * insensitive, so "R&D" is indistinguishable from a deliberate colour change. Bukkit's
     * own translateAlternateColorCodes does the same thing. Anyone who needs a literal
     * ampersand before a letter a-f, k-o, r or a digit has to avoid it; everywhere else it
     * now survives. Pinned so a later "fix" does not quietly widen the escape rules.
     */
    @Test
    @DisplayName("an ampersand before a real code is a code, whatever was meant")
    void ampersandBeforeACodeLetterIsStillACode() {
        assertEquals("R§D", TextUtil.colorize("R&D"));
        assertEquals("Q§A", TextUtil.colorize("Q&A"));
    }

    @Test
    @DisplayName("an ampersand at the very end has nothing to consume")
    void trailingAmpersand() {
        assertEquals("ends with &", TextUtil.colorize("ends with &"));
        assertEquals("&", TextUtil.colorize("&"));
    }

    @Test
    @DisplayName("a doubled ampersand keeps the first and translates the second")
    void doubledAmpersand() {
        assertEquals("&§a", TextUtil.colorize("&&a"));
    }

    @Test
    @DisplayName("an unknown code is not a code")
    void unknownCodeIsLeftAlone() {
        assertEquals("&z &g &+ & ", TextUtil.colorize("&z &g &+ & "));
    }

    @Test
    void nullAndEmptyAreHandled() {
        assertEquals(null, TextUtil.colorize(null));
        assertEquals("", TextUtil.colorize(""));
        assertEquals("no ampersand here", TextUtil.colorize("no ampersand here"));
    }

    /**
     * The defect that actually shipped. Every message the plugin sends goes through
     * colorize(), so a stray section sign in the resource is visible to every server owner.
     */
    @Test
    @DisplayName("no shipped message renders a section sign the client cannot resolve")
    void shippedMessagesRenderCleanly() throws IOException {
        List<String> bad = new ArrayList<>();
        for (String resource : new String[]{"/messages.yml", "/config.yml"}) {
            for (String line : read(resource).split("\n")) {
                String rendered = TextUtil.colorize(line);
                int at = -1;
                while ((at = rendered.indexOf('§', at + 1)) > -1) {
                    boolean resolvable = at + 1 < rendered.length()
                            && "0123456789abcdefklmnorABCDEFKLMNOR".indexOf(rendered.charAt(at + 1)) > -1;
                    if (!resolvable) bad.add(resource + ": " + line.trim());
                }
            }
        }
        assertTrue(bad.isEmpty(), "these lines render a bare section sign:\n" + String.join("\n", bad));
    }

    @ParameterizedTest
    @ValueSource(strings = {"&a", "&1&2", "plain", "a & b", "trailing &"})
    @DisplayName("colourising twice changes nothing the second time")
    void idempotentOnItsOwnOutput(String input) {
        String once = TextUtil.colorize(input);
        assertEquals(once, TextUtil.colorize(once));
    }

    private String read(String resource) throws IOException {
        try (InputStream in = getClass().getResourceAsStream(resource)) {
            if (in == null) throw new IOException("resource missing: " + resource);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
