package de.empireblocks.viewDistanceTweaks.util;

import java.io.File;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Names the plugins that are able to write view or simulation distance.
 *
 * When the engine finds its own setting overwritten it can say that something else writes
 * these fields, but not what. There is no event for World#setViewDistance and no caller
 * left on the stack by the time the next check notices, so the writer cannot be caught in
 * the act. What can be done is to ask which plugins are even capable of it: a call to
 * setViewDistance leaves the method name in the calling class's constant pool as plain
 * UTF-8, and Bukkit API names survive obfuscation because they are resolved externally.
 * Scanning the jars therefore finds every plugin that could be responsible.
 *
 * This produces CANDIDATES and nothing stronger. A plugin whose view-distance feature is
 * switched off still matches, and Player#setViewDistance carries the same name as the world
 * method, so per-player plugins match without ever touching a world. Callers must present
 * the result as "these can", never as "this did" - the point is to turn forty plugins into
 * two worth looking at, not to accuse one of them.
 *
 * Reads jars off disk, so it belongs on an async thread and is worth doing once per server
 * start rather than per world.
 */
public final class DistanceWriterScanner {

    private DistanceWriterScanner() {}

    /** Bukkit method names that change a world's distances. Player#* shares the spelling. */
    private static final String[] NEEDLES = {"setViewDistance", "setSimulationDistance"};

    /** Guards against a pathological jar; a plugin is decided long before this. */
    private static final int MAX_ENTRIES = 20_000;

    /**
     * Plugin names from the jars in {@code pluginsDir} whose bytecode mentions one of the
     * distance setters, in the order the directory lists them.
     */
    public static List<String> candidates(File pluginsDir) {
        List<String> found = new ArrayList<>();
        File[] jars = pluginsDir == null ? null
                : pluginsDir.listFiles(f -> f.isFile() && f.getName().toLowerCase().endsWith(".jar"));
        if (jars == null) return found;

        java.util.Arrays.sort(jars);
        for (File jar : jars) {
            try (ZipFile zip = new ZipFile(jar)) {
                if (mentionsASetter(zip)) found.add(pluginName(zip, jar));
            } catch (Throwable ignored) {
                // A jar that cannot be opened is not evidence of anything. Skipping it
                // costs one name in a hint; failing here would cost the whole hint.
            }
        }
        return found;
    }

    private static boolean mentionsASetter(ZipFile zip) throws Exception {
        Enumeration<? extends ZipEntry> entries = zip.entries();
        int seen = 0;
        while (entries.hasMoreElements() && seen++ < MAX_ENTRIES) {
            ZipEntry entry = entries.nextElement();
            if (entry.isDirectory() || !entry.getName().endsWith(".class")) continue;
            try (InputStream in = zip.getInputStream(entry)) {
                if (containsAny(in.readAllBytes())) return true;
            } catch (Throwable ignored) {
                // One unreadable class does not settle the jar; keep looking.
            }
        }
        return false;
    }

    /**
     * Plain byte search. The constant pool stores names as modified UTF-8, which is
     * identical to ASCII for these, so no class parsing is needed to find them.
     */
    private static boolean containsAny(byte[] bytes) {
        for (String needle : NEEDLES) {
            byte[] pattern = needle.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
            outer:
            for (int i = 0; i + pattern.length <= bytes.length; i++) {
                for (int j = 0; j < pattern.length; j++) {
                    if (bytes[i + j] != pattern[j]) continue outer;
                }
                return true;
            }
        }
        return false;
    }

    /** The name from plugin.yml, falling back to the file name. */
    private static String pluginName(ZipFile zip, File jar) {
        ZipEntry yml = zip.getEntry("plugin.yml");
        if (yml != null) {
            try (InputStream in = zip.getInputStream(yml)) {
                for (String line : new String(in.readAllBytes(),
                        java.nio.charset.StandardCharsets.UTF_8).split("\n")) {
                    String trimmed = line.trim();
                    if (!trimmed.startsWith("name:")) continue;
                    String name = trimmed.substring(5).trim().replace("\"", "").replace("'", "");
                    if (!name.isEmpty()) return name;
                }
            } catch (Throwable ignored) {
                // Fall through to the file name.
            }
        }
        return jar.getName().replaceAll("\\.jar$", "");
    }
}
