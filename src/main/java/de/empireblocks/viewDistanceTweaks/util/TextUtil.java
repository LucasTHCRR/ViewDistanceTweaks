package de.empireblocks.viewDistanceTweaks.util;

/** Small text helpers shared across the engine and command layer. */
public final class TextUtil {

    private TextUtil() {}

    /** The codes Minecraft recognises after a section sign: colours, formats, reset. */
    private static final String CODES = "0123456789abcdefklmnorABCDEFKLMNOR";

    /**
     * Turns {@code &} colour codes into the section signs the client renders.
     *
     * FIX: this replaced every {@code &} in the string, whether or not a code followed, so
     * an ampersand written as a word ate itself and left a bare section sign behind. The
     * shipped help line for /vdt mspt read "Show MSPT, TPS § variance" on every server
     * because of it, and any admin writing "&" in a custom message or announce-format got
     * the same. A section sign the client cannot resolve is not an error either, so nothing
     * ever reported it.
     *
     * Only {@code &} directly followed by a code is translated now, which is what
     * Bukkit's own translateAlternateColorCodes does; a trailing {@code &} or one followed
     * by anything else is left standing as the character the author typed.
     */
    public static String colorize(String s) {
        if (s == null || s.indexOf('&') < 0) return s;
        char[] chars = s.toCharArray();
        for (int i = 0; i < chars.length - 1; i++) {
            if (chars[i] == '&' && CODES.indexOf(chars[i + 1]) > -1) {
                chars[i] = '§';
                // Skip the code itself, so "&&a" keeps its first ampersand rather than
                // having it consumed as the start of a second, overlapping code.
                i++;
            }
        }
        return new String(chars);
    }

    public static int parseInt(String s, int def) {
        try { return Integer.parseInt(s); } catch (NumberFormatException e) { return def; }
    }
}
