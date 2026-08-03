package de.empireblocks.viewDistanceTweaks.util;

/** Small text helpers shared across the engine and command layer. */
public final class TextUtil {

    private TextUtil() {}

    // FIX: colorize() only applied to the message, never to world names
    public static String colorize(String s) {
        return s.replace("&", "§");
    }

    public static int parseInt(String s, int def) {
        try { return Integer.parseInt(s); } catch (NumberFormatException e) { return def; }
    }
}
