package de.empireblocks.viewDistanceTweaks.integration;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import de.empireblocks.viewDistanceTweaks.config.VdtConfig;
import de.empireblocks.viewDistanceTweaks.util.SchedulerAdapter;
import org.bukkit.Bukkit;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;

/**
 * Polls Modrinth for the newest version of this plugin. {@link #checkForUpdates()} blocks,
 * so call it through {@link SchedulerAdapter#runAsync}.
 *
 * Up to 2.7 this pulled the first "version_number" out of the raw JSON with indexOf and
 * compared it to the running version with equals. That was enough to print a notice, but
 * not to decide whether to DOWNLOAD something: it ignored which Minecraft versions and
 * loaders a release declares, treated any difference as "newer" (so a rolled-back release
 * looked like an update), and would happily have matched a "version_number" appearing
 * somewhere inside a changelog. Everything below exists because {@link AutoUpdater} acts
 * on the result instead of merely printing it.
 */
public final class UpdateChecker {

    /** Loaders whose files run on this plugin's supported platforms. */
    private static final List<String> ACCEPTED_LOADERS =
            List.of("paper", "bukkit", "spigot", "folia", "purpur");

    /** The one file of a Modrinth version we care about, plus what we need to verify it. */
    public record ModrinthVersion(String versionNumber, String versionType, String fileName,
                                  String downloadUrl, String sha512, long fileSize) {}

    private final JavaPlugin       plugin;
    private final VdtConfig        config;
    private final String           modrinthProjectId;
    private final SchedulerAdapter scheduler;

    private volatile String          latestVersion = null; // null = not checked yet
    private volatile ModrinthVersion latest        = null;

    public UpdateChecker(JavaPlugin plugin, VdtConfig config, String modrinthProjectId, SchedulerAdapter scheduler) {
        this.plugin = plugin;
        this.config = config;
        this.modrinthProjectId = modrinthProjectId;
        this.scheduler = scheduler;
    }

    public String getLatestVersion() {
        return latestVersion;
    }

    /** Full details of the newest compatible version, or null if none was found yet. */
    public ModrinthVersion getLatest() {
        return latest;
    }

    /** True once a check found something strictly newer than what is running. */
    public boolean isNewerAvailable() {
        return latestVersion != null && compareVersions(latestVersion, currentVersion()) > 0;
    }

    public String currentVersion() {
        return plugin.getDescription().getVersion();
    }

    // -------------------------------------------------------------------------
    // Check
    // -------------------------------------------------------------------------

    public void checkForUpdates() {
        HttpURLConnection conn = null;
        try {
            URL url = java.net.URI.create("https://api.modrinth.com/v2/project/"
                    + modrinthProjectId + "/version").toURL();
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setRequestProperty("User-Agent", userAgent());
            conn.setRequestProperty("Accept", "application/json");
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(10000);

            if (conn.getResponseCode() != 200) {
                plugin.getLogger().warning("Update check failed: Modrinth answered HTTP " + conn.getResponseCode());
                return;
            }

            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
            }

            ModrinthVersion best = pickBest(JsonParser.parseString(sb.toString()).getAsJsonArray());
            if (best == null) {
                plugin.getLogger().info("Update check: no version on Modrinth matches this server.");
                return;
            }

            latest        = best;
            latestVersion = best.versionNumber();

            String current = currentVersion();
            boolean newer  = compareVersions(latestVersion, current) > 0;

            // Logging touches nothing thread-sensitive, but stays on the main thread so the
            // lines cannot interleave with whatever else is being logged mid-tick.
            scheduler.runGlobal(() -> {
                if (newer) {
                    plugin.getLogger().warning("=====================================");
                    plugin.getLogger().warning("Update available: " + current + " -> " + latestVersion);
                    plugin.getLogger().warning("https://modrinth.com/project/" + modrinthProjectId);
                    plugin.getLogger().warning("=====================================");
                } else {
                    plugin.getLogger().info("Plugin is up to date. (" + current + ")");
                }
            });

        } catch (Exception e) {
            plugin.getLogger().warning("Update check failed: " + e);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    public String userAgent() {
        // Modrinth asks for a contactable agent string rather than a bare library default.
        return "LucasTHCR/ViewDistanceTweaks/" + currentVersion() + " (modrinth.com/plugin/viewdistancetweaks)";
    }

    /**
     * Newest version from the list that this server could actually run.
     *
     * Modrinth returns newest first, but that ordering is by publish date, and a hotfix
     * for an older branch can be published after a newer release. So every entry is
     * checked and the highest version number wins rather than the first match.
     */
    private ModrinthVersion pickBest(JsonArray versions) {
        String serverMc = serverMinecraftVersion();
        ModrinthVersion best = null;

        for (JsonElement el : versions) {
            if (!el.isJsonObject()) continue;
            JsonObject v = el.getAsJsonObject();

            String type = optString(v, "version_type", "release").toLowerCase(Locale.ROOT);
            if (!config.autoUpdateAcceptedTypes.contains(type)) continue;

            if (!hasAcceptedLoader(v)) continue;
            if (config.autoUpdateRequireMatchingGameVersion && !supportsGameVersion(v, serverMc)) continue;

            JsonArray files = v.getAsJsonArray("files");
            if (files == null || files.isEmpty()) continue;

            JsonObject file = primaryFile(files);
            if (file == null) continue;

            JsonObject hashes = file.getAsJsonObject("hashes");
            String sha512 = hashes == null ? null : optString(hashes, "sha512", null);
            // No hash means no way to prove the download arrived intact, and this file is
            // about to be staged as the plugin's own replacement. Skip it.
            if (sha512 == null || sha512.isEmpty()) continue;

            ModrinthVersion candidate = new ModrinthVersion(
                    optString(v, "version_number", null),
                    type,
                    optString(file, "filename", null),
                    optString(file, "url", null),
                    sha512,
                    file.has("size") ? file.get("size").getAsLong() : -1L);

            if (candidate.versionNumber() == null || candidate.downloadUrl() == null
                    || candidate.fileName() == null) continue;

            if (best == null || compareVersions(candidate.versionNumber(), best.versionNumber()) > 0) {
                best = candidate;
            }
        }
        return best;
    }

    private static JsonObject primaryFile(JsonArray files) {
        for (JsonElement f : files) {
            JsonObject o = f.getAsJsonObject();
            if (o.has("primary") && o.get("primary").getAsBoolean()) return o;
        }
        return files.get(0).getAsJsonObject();
    }

    private static boolean hasAcceptedLoader(JsonObject v) {
        JsonArray loaders = v.getAsJsonArray("loaders");
        if (loaders == null) return false;
        for (JsonElement l : loaders) {
            if (ACCEPTED_LOADERS.contains(l.getAsString().toLowerCase(Locale.ROOT))) return true;
        }
        return false;
    }

    private static boolean supportsGameVersion(JsonObject v, String serverMc) {
        if (serverMc == null) return true; // could not determine ours - do not veto on a guess
        JsonArray gameVersions = v.getAsJsonArray("game_versions");
        if (gameVersions == null) return false;
        for (JsonElement g : gameVersions) {
            if (g.getAsString().equalsIgnoreCase(serverMc)) return true;
        }
        return false;
    }

    /** "1.21.4" for a server reporting "1.21.4-R0.1-SNAPSHOT". Null if it cannot be read. */
    static String serverMinecraftVersion() {
        try {
            // Paper exposes this directly; older/other forks only have getBukkitVersion().
            return (String) Bukkit.class.getMethod("getMinecraftVersion").invoke(null);
        } catch (Throwable ignored) {
            try {
                String bukkit = Bukkit.getBukkitVersion();   // e.g. 1.21.4-R0.1-SNAPSHOT
                int dash = bukkit.indexOf('-');
                return dash > 0 ? bukkit.substring(0, dash) : bukkit;
            } catch (Throwable t) {
                return null;
            }
        }
    }

    private static String optString(JsonObject o, String key, String fallback) {
        JsonElement e = o.get(key);
        return e == null || e.isJsonNull() ? fallback : e.getAsString();
    }

    // -------------------------------------------------------------------------
    // Version comparison
    // -------------------------------------------------------------------------

    /**
     * Compares versions like "2.7.1-RELEASE": negative if a &lt; b, 0 if equal.
     *
     * The leading dot-separated numeric part decides, so 2.11 outranks 2.9 the way a plain
     * string comparison never would. A missing component counts as 0, which makes 2.7 older
     * than 2.7.1 and equal to 2.7.0. Anything unparseable falls back to a string comparison
     * rather than claiming an update exists.
     *
     * FIX: the numbers used to be the whole answer, on the stated grounds that ranking the
     * suffix would make an alpha "look older than the release it follows" and never reach
     * anyone who asked for alphas. That does not follow - 2.11.0-ALPHA outranks 2.10.8 on
     * the numbers alone, which is the case the argument was about, and the suffix is only
     * consulted when the numbers tie. What the rule actually did was hide a promotion:
     * 2.11.0-RELEASE and 2.11.0-ALPHA compared EQUAL, so a server running the alpha was
     * never told the finished version existed, and auto-update never staged it. Nor could
     * this project publish a stable under the number its own pre-release already carried -
     * it had to burn a patch number to make the release visible at all.
     *
     * Ties are therefore broken by {@link #channelRank}, the way semantic versioning does
     * it: a pre-release ranks below the release with the same numbers. Unknown suffixes
     * rank as a release, so an unrecognised scheme keeps behaving exactly as it did rather
     * than being guessed into an update that does not exist.
     */
    public static int compareVersions(String a, String b) {
        if (a == null || b == null) return 0;
        int[] pa = numericParts(a);
        int[] pb = numericParts(b);
        if (pa.length == 0 || pb.length == 0) return a.compareToIgnoreCase(b);

        for (int i = 0; i < Math.max(pa.length, pb.length); i++) {
            int x = i < pa.length ? pa[i] : 0;
            int y = i < pb.length ? pb[i] : 0;
            if (x != y) return Integer.compare(x, y);
        }
        return Integer.compare(channelRank(a), channelRank(b));
    }

    /**
     * Where this version's suffix sits relative to the finished release: 0 for the earliest
     * pre-release, 3 for a release.
     *
     * Only used to break a numeric tie. Anything not recognised counts as a release, which
     * is the conservative end - it can only ever withhold an update, never invent one.
     */
    static int channelRank(String version) {
        String suffix = suffixOf(version);
        if (suffix.startsWith("ALPHA") || suffix.startsWith("SNAPSHOT")
                || suffix.startsWith("DEV") || suffix.startsWith("PRE")) return 0;
        if (suffix.startsWith("BETA")) return 1;
        if (suffix.startsWith("RC")) return 2;
        return 3;
    }

    /** The part after the numeric head, without build metadata or its separator, uppercased. */
    private static String suffixOf(String version) {
        String tail = version.substring(numericHeadEnd(version));
        // "+build3" is metadata and carries no precedence, in semver or here.
        int plus = tail.indexOf('+');
        if (plus >= 0) tail = tail.substring(0, plus);
        int start = 0;
        while (start < tail.length()
                && (tail.charAt(start) == '-' || tail.charAt(start) == '_' || tail.charAt(start) == '.')) {
            start++;
        }
        return tail.substring(start).toUpperCase(Locale.ROOT);
    }

    /**
     * Index of the first character that is neither a digit nor a dot - where the version
     * number stops and its channel begins. Shared so the two readings cannot drift apart.
     */
    private static int numericHeadEnd(String version) {
        int end = 0;
        while (end < version.length()
                && (Character.isDigit(version.charAt(end)) || version.charAt(end) == '.')) {
            end++;
        }
        return end;
    }

    private static int[] numericParts(String version) {
        // "2.7.1-RELEASE" and "2.7.1+build3" both reduce to "2.7.1".
        String head = version.substring(0, numericHeadEnd(version));
        if (head.isEmpty()) return new int[0];

        String[] raw = head.split("\\.");
        int[] out = new int[raw.length];
        for (int i = 0; i < raw.length; i++) {
            try {
                out[i] = raw[i].isEmpty() ? 0 : Integer.parseInt(raw[i]);
            } catch (NumberFormatException e) {
                out[i] = 0;
            }
        }
        return out;
    }
}
