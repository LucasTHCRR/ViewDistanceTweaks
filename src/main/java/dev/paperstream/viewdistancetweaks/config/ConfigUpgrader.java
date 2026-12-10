package dev.paperstream.viewdistancetweaks.config;

import de.empireblocks.updaterapi.config.VersionedUpgrader;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Brings an older config.yml up to date without throwing away what is in it. */
public final class ConfigUpgrader {

    private ConfigUpgrader() {}

    /** What an upgrade did, so the caller can report it and tests can assert on it. */
    public record Result(List<String> added, List<String> retuned, boolean versionBumped, String failure) {
        public boolean changedAnything() { return !added.isEmpty() || !retuned.isEmpty() || versionBumped; }
        public static Result nothing()          { return new Result(List.of(), List.of(), false, null); }
        public static Result failed(String why) { return new Result(List.of(), List.of(), false, why); }
    }

    /**
     * A shipped default that changed in config version {@code since}. Only a file that still
     * holds {@code oldValue} gets the new one; anything an admin typed stays as it is.
     * {@code block} is the top-level block the key sits in, or null for a top-level key.
     */
    record Retune(int since, String release, String block, String key, String oldValue, String newValue) {}

    // Measured in 2.14: on fresh terrain the old values let the distance climb while single
    // ticks took over a second, because a one-minute average hid them and the generation
    // safeguard was off.
    static final List<Retune> RETUNED = List.of(
            new Retune(4, "2.14", "reactive-mode-settings", "collection-period", "1200", "200"),
            new Retune(4, "2.14", "chunk-generation-safeguard", "enabled", "false", "true"),
            new Retune(4, "2.14", "chunk-generation-safeguard", "chunks-per-second-threshold", "15", "8"),
            new Retune(4, "2.14", "chunk-generation-safeguard", "emergency-view-distance", "-1", "8"),
            // 2.15.1 lieferte 20 aus, echte Daten zeigten unnoetige Senkungen bei 24 bis 29 ms bei vollen 20 TPS
            new Retune(6, "2.16", "chunk-generation-safeguard", "min-mspt", "20", "30"));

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
            int fileVersion = readVersion(existing);

            // update-checker was renamed to update-notify in 2.8.3. Carrying the key over keeps
            // an admin's "false" from being replaced by the new default.
            String renamed = renameLegacyKeys(existing);
            if (!renamed.equals(existing)) {
                Files.copy(userConfig, userConfig.resolveSibling(userConfig.getFileName() + ".bak"),
                        StandardCopyOption.REPLACE_EXISTING);
                Files.writeString(userConfig, renamed, StandardCharsets.UTF_8);
            }

            // Only what a release really brought is added: the shipped file of every config
            // version is compared with the next one, so an option the admin deleted stays gone.
            VersionedUpgrader.Result added = VersionedUpgrader.upgrade(userConfig, history(shippedYaml, targetVersion));
            if (added.failure() != null) return Result.failed(added.failure());

            String merged = Files.readString(userConfig, StandardCharsets.UTF_8);
            List<String> retuned = new ArrayList<>();
            String retunedText = retune(merged, fileVersion, retuned);
            if (!retuned.isEmpty()) {
                Path backup = userConfig.resolveSibling(userConfig.getFileName() + ".bak");
                if (!Files.exists(backup)) Files.copy(userConfig, backup);
                Files.writeString(userConfig, retunedText, StandardCharsets.UTF_8);
            }

            boolean bumped = added.fromVersion() < added.toVersion();
            if (added.added().isEmpty() && retuned.isEmpty() && !bumped && renamed.equals(existing)) {
                return Result.nothing();
            }
            return new Result(added.added(), retuned, bumped, null);
        } catch (IOException | RuntimeException e) {
            // An upgrade that cannot be completed must not stop the plugin from starting on
            // the config the server already has.
            return Result.failed(e.toString());
        }
    }

    /** The shipped file of every config version below the target, plus the current one. */
    static Map<Integer, String> history(String shippedYaml, int targetVersion) throws IOException {
        Map<Integer, String> history = new TreeMap<>();
        for (int v = 1; v < targetVersion; v++) {
            try (InputStream in = ConfigUpgrader.class.getResourceAsStream("/config-history/config-v" + v + ".yml")) {
                if (in != null) history.put(v, new String(in.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        history.put(targetVersion, shippedYaml);
        return history;
    }

    static String renameLegacyKeys(String yaml) {
        if (declaresKey(yaml, "update-notify") || !declaresKey(yaml, "update-checker")) return yaml;
        return Pattern.compile("^update-checker:", Pattern.MULTILINE).matcher(yaml).replaceFirst("update-notify:");
    }

    /** Every top-level key in the document, mapped to {firstLine, lineAfterItsContent}. */
    static Map<String, int[]> topLevelRanges(String[] lines) {
        Map<String, int[]> ranges = new LinkedHashMap<>();
        Pattern topLevel = Pattern.compile("^([A-Za-z0-9_-]+):.*$");
        int i = 0;
        while (i < lines.length) {
            if (!topLevel.matcher(lines[i]).matches()) { i++; continue; }
            int end = i + 1;
            while (end < lines.length && !topLevel.matcher(lines[end]).matches()) end++;
            // Trailing blanks and comments introduce whatever comes next, so the block's own
            // content ends before them - which is also where anything added to it belongs.
            int stop = end;
            while (stop > i + 1 && (lines[stop - 1].isBlank() || lines[stop - 1].strip().startsWith("#"))) stop--;
            ranges.put(topLevel.matcher(lines[i]).replaceFirst("$1"), new int[]{i, stop});
            i = end;
        }
        return ranges;
    }

    /**
     * Moves untouched old defaults to their new values, for files older than config version 4.
     *
     * ticks-per-check is special: it went from 600 to 200, so every confirmation now costs a
     * third of the time. Each passed-checks-for-increase in the file, profiles included, is
     * tripled along with it, so a server keeps the climbing pace its admin chose.
     */
    static String retune(String yaml, int fileVersion, List<String> changed) {
        boolean crlf = yaml.contains("\r\n");
        String[] lines = yaml.split("\r?\n", -1);

        if (fileVersion < 4 && setIfEquals(lines, null, "ticks-per-check", "600", "200", "2.14")) {
            changed.add("ticks-per-check");
            Map<String, int[]> ranges = topLevelRanges(lines);
            for (int i = 0; i < lines.length; i++) {
                boolean topLevel = lines[i].startsWith("passed-checks-for-increase:");
                int[] profiles = ranges.get("profiles");
                boolean inProfiles = profiles != null && i > profiles[0] && i < profiles[1];
                if (!topLevel && !inProfiles) continue;
                Matcher m = valueLine("passed-checks-for-increase").matcher(lines[i]);
                if (!m.matches()) continue;
                try {
                    int tripled = Integer.parseInt(m.group(2)) * 3;
                    lines[i] = m.group(1) + tripled + note(m.group(3), "tripled in 2.14 with ticks-per-check, was " + m.group(2));
                    changed.add(topLevel ? "passed-checks-for-increase" : "profiles: passed-checks-for-increase");
                } catch (NumberFormatException ignored) {
                    // Not a whole number; VdtConfig warns about that on its own.
                }
            }
        }
        for (Retune r : RETUNED) {
            if (fileVersion < r.since() && setIfEquals(lines, r.block(), r.key(), r.oldValue(), r.newValue(), r.release())) {
                changed.add(r.block() == null ? r.key() : r.block() + "." + r.key());
            }
        }
        return String.join(crlf ? "\r\n" : "\n", lines);
    }

    /** {@code key: value}, keeping the indentation and any comment behind it. */
    private static Pattern valueLine(String key) {
        return Pattern.compile("^(\\s*" + Pattern.quote(key) + ":\\s*)([^\\s#]+)(\\s*(?:#.*)?)$");
    }

    /**
     * The comment block above a retuned key still describes the old value, so the line says
     * what happened. A comment the admin wrote on that line is kept instead.
     */
    private static String note(String trailing, String text) {
        return trailing.isBlank() ? "  # " + text : trailing;
    }

    private static boolean setIfEquals(String[] lines, String block, String key, String oldValue, String newValue, String release) {
        int from = 0, to = lines.length;
        if (block != null) {
            int[] range = topLevelRanges(lines).get(block);
            if (range == null) return false;
            from = range[0] + 1;
            to = range[1];
        }
        Pattern p = valueLine(key);
        for (int i = from; i < to; i++) {
            if (block == null && Character.isWhitespace(lines[i].isEmpty() ? 'x' : lines[i].charAt(0))) continue;
            Matcher m = p.matcher(lines[i]);
            if (!m.matches()) continue;
            if (!m.group(2).equals(oldValue)) return false;
            lines[i] = m.group(1) + newValue + note(m.group(3), "new default since " + release + ", was " + oldValue);
            return true;
        }
        return false;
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
