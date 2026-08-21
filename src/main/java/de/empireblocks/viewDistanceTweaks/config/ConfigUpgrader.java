package de.empireblocks.viewDistanceTweaks.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Brings an older config.yml up to date without throwing away what is in it.
 *
 * Bukkit writes the bundled config only when the file is missing, so a server that has ever
 * started keeps its original copy forever. Every option added since then is absent, the
 * feature behind it silently runs on a code default, and the only advice the plugin could
 * offer was "rename the file and restart" — which costs the admin every value they had
 * tuned. The version marker was never written back either, so the warning repeated on every
 * start and every reload with no way to satisfy it short of editing YAML by hand.
 *
 * The missing blocks are appended verbatim from the bundled file, comments and all. Two
 * decisions keep that safe:
 *
 * 1. Nothing existing is ever rewritten. Blocks are appended and the version line is
 *    replaced in place — YAML does not care what order top-level keys appear in, so
 *    appending cannot change the meaning of anything already there.
 * 2. A copy is kept as config.yml.bak before the first write, because being wrong about
 *    someone's configuration should cost them a rename, not their afternoon.
 */
public final class ConfigUpgrader {

    private ConfigUpgrader() {}

    /** Top-level blocks worth naming to an admin, in the order they appear in the file. */
    private static final List<String> KNOWN_BLOCKS = List.of(
            "update-notify", "auto-update", "idle-pregeneration", "predictive-preloading",
            "afk-player-throttling", "chunk-generation-safeguard", "density-based-scaling",
            "emergency-relief", "memory-safeguard", "profiles", "startup-grace",
            "per-player-fixed-view-distance", "per-player-fixed-simulation-distance");

    /** What an upgrade did, so the caller can report it and tests can assert on it. */
    public record Result(List<String> added, boolean versionBumped, String failure) {
        public boolean changedAnything() { return !added.isEmpty() || versionBumped; }
        public static Result nothing()          { return new Result(List.of(), false, null); }
        public static Result failed(String why) { return new Result(List.of(), false, why); }
    }

    /**
     * Appends whatever the user's file is missing and brings its version marker up to date.
     *
     * @param userConfig   the config.yml in the plugin's data folder
     * @param shippedYaml  the bundled config.yml, read as text so its comments survive
     * @param targetVersion the version the current build ships
     */
    public static Result upgrade(Path userConfig, String shippedYaml, int targetVersion) {
        try {
            if (!Files.isRegularFile(userConfig)) return Result.nothing();

            String existing = Files.readString(userConfig, StandardCharsets.UTF_8);
            Map<String, String> shippedBlocks = topLevelBlocks(shippedYaml);

            List<String> missing = new ArrayList<>();
            for (String key : KNOWN_BLOCKS) {
                if (shippedBlocks.containsKey(key) && !declaresKey(existing, key)) missing.add(key);
            }

            boolean needsVersion = readVersion(existing) < targetVersion;
            if (missing.isEmpty() && !needsVersion) return Result.nothing();

            // One backup per upgrade, taken before anything is written.
            Files.copy(userConfig, userConfig.resolveSibling(userConfig.getFileName() + ".bak"),
                    StandardCopyOption.REPLACE_EXISTING);

            StringBuilder out = new StringBuilder(setVersion(existing, targetVersion));
            if (!missing.isEmpty()) {
                if (out.charAt(out.length() - 1) != '\n') out.append('\n');
                out.append("\n\n# ============================================================\n");
                out.append("#   ADDED BY AN UPDATE\n");
                out.append("#   These blocks were missing from this file and were running on\n");
                out.append("#   built-in defaults. They are appended here with their original\n");
                out.append("#   comments; move them wherever you like.\n");
                out.append("# ============================================================\n");
                for (String key : missing) {
                    out.append('\n').append(shippedBlocks.get(key));
                    if (out.charAt(out.length() - 1) != '\n') out.append('\n');
                }
            }

            Files.writeString(userConfig, out.toString(), StandardCharsets.UTF_8);
            return new Result(missing, needsVersion, null);
        } catch (IOException | RuntimeException e) {
            // An upgrade that cannot be completed must not stop the plugin from starting on
            // the config the server already has.
            return Result.failed(e.toString());
        }
    }

    /**
     * Splits a YAML document into its top-level blocks, each carrying the comment lines
     * written directly above it.
     *
     * The comments are the reason this works on text rather than through the YAML API: a
     * parse-and-rewrite would hand back a valid file with every explanation stripped out.
     */
    static Map<String, String> topLevelBlocks(String yaml) {
        Map<String, String> blocks = new LinkedHashMap<>();
        String[] lines = yaml.split("\n", -1);

        Pattern topLevel = Pattern.compile("^([A-Za-z0-9_-]+):.*$");
        int i = 0;
        while (i < lines.length) {
            Matcher m = topLevel.matcher(lines[i]);
            if (!m.matches()) { i++; continue; }

            String key = m.group(1);
            // Walk back over the comment block that introduces this key, stopping at a
            // blank line or at another key's content.
            int start = i;
            while (start > 0 && lines[start - 1].startsWith("#")) start--;

            int end = i + 1;
            while (end < lines.length && !topLevel.matcher(lines[end]).matches()) end++;
            // Trailing comments belong to whatever comes next, not to this block.
            int stop = end;
            while (stop > i + 1 && (lines[stop - 1].isBlank() || lines[stop - 1].startsWith("#"))) stop--;

            blocks.put(key, String.join("\n", java.util.Arrays.copyOfRange(lines, start, stop)));
            i = end;
        }
        return blocks;
    }

    /** Whether the document sets this key at the top level, ignoring commented-out copies. */
    static boolean declaresKey(String yaml, String key) {
        return Pattern.compile("^" + Pattern.quote(key) + ":", Pattern.MULTILINE)
                .matcher(yaml).find();
    }

    static int readVersion(String yaml) {
        Matcher m = Pattern.compile("^version:\\s*(\\d+)", Pattern.MULTILINE).matcher(yaml);
        return m.find() ? Integer.parseInt(m.group(1)) : 1;
    }

    /** Replaces the version marker, or introduces one when the file predates it entirely. */
    static String setVersion(String yaml, int version) {
        Matcher m = Pattern.compile("^version:\\s*\\d+.*$", Pattern.MULTILINE).matcher(yaml);
        if (m.find()) return m.replaceFirst(Matcher.quoteReplacement("version: " + version));
        return "version: " + version + "\n" + yaml;
    }
}
