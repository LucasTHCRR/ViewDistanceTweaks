package dev.paperstream.viewdistancetweaks.util;

/** Small text helpers shared across the engine and command layer. */
public final class TextUtil {

    private TextUtil() {}

    /** The codes Minecraft recognises after a section sign: colours, formats, reset. */
    private static final String CODES = "0123456789abcdefklmnorABCDEFKLMNOR";

    /**
     * Turns {@code &} colour codes into section signs, like Bukkit's
     * translateAlternateColorCodes. An {@code &} not followed by a code is left alone.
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
