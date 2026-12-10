package dev.paperstream.viewdistancetweaks.integration;

import de.empireblocks.updaterapi.UpdateVersion;
import de.empireblocks.updaterapi.UpdaterAPI;
import de.empireblocks.updaterapi.Versions;
import de.empireblocks.updaterapi.provider.HangarProvider;
import de.empireblocks.updaterapi.provider.ModrinthProvider;
import dev.paperstream.viewdistancetweaks.config.VdtConfig;
import dev.paperstream.viewdistancetweaks.util.SchedulerAdapter;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Looks for the newest version through the updater-api (Modrinth and Hangar).
 * {@link #checkForUpdates()} blocks, so call it through {@link SchedulerAdapter#runAsync}.
 */
public final class UpdateChecker {

    private static final String HANGAR_OWNER = "LucasTHCR";
    private static final String HANGAR_SLUG  = "ViewDistanceTweaks";

    private final JavaPlugin       plugin;
    private final VdtConfig        config;
    private final String           modrinthProjectId;
    private final SchedulerAdapter scheduler;

    private volatile String        latestVersion = null; // null = not checked yet
    private volatile UpdateVersion latest        = null;
    private volatile UpdaterAPI    api           = null;

    public UpdateChecker(JavaPlugin plugin, VdtConfig config, String modrinthProjectId, SchedulerAdapter scheduler) {
        this.plugin = plugin;
        this.config = config;
        this.modrinthProjectId = modrinthProjectId;
        this.scheduler = scheduler;
    }

    public String getLatestVersion() {
        return latestVersion;
    }

    /** Details of the newest compatible version, or null if none was found yet. */
    public UpdateVersion getLatest() {
        return latest;
    }

    /** The api instance of the last check, used to stage the download. */
    UpdaterAPI api() {
        return api;
    }

    /** True once a check found something strictly newer than what is running. */
    public boolean isNewerAvailable() {
        return latestVersion != null && compareVersions(latestVersion, currentVersion()) > 0;
    }

    public String currentVersion() {
        return plugin.getDescription().getVersion();
    }

    public void checkForUpdates() {
        try {
            String agent = userAgent();
            Set<String> types = new HashSet<>();
            for (String type : config.autoUpdateAcceptedTypes) types.add(type.toLowerCase(Locale.ROOT));

            UpdaterAPI.Builder builder = UpdaterAPI.builder(currentVersion(), agent)
                    .acceptedTypes(types)
                    .logger(plugin.getLogger())
                    .addProvider(new ModrinthProvider(modrinthProjectId, agent))
                    .addProvider(new HangarProvider(HANGAR_OWNER, HANGAR_SLUG, agent));
            if (config.autoUpdateRequireMatchingGameVersion) builder.detectMinecraftVersion();
            UpdaterAPI built = builder.build();

            UpdaterAPI.UpdateCheckResult result = built.checkForUpdates();
            if (!result.found()) {
                plugin.getLogger().info("Update check: no version matches this server.");
                return;
            }

            api           = built;
            latest        = result.best();
            latestVersion = latest.versionNumber();

            String current = currentVersion();
            boolean newer  = compareVersions(latestVersion, current) > 0;

            // Logging stays on the main thread so the lines cannot interleave with whatever
            // else is being logged mid-tick.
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
        }
    }

    public String userAgent() {
        // Modrinth asks for a contactable agent string rather than a bare library default.
        return "LucasTHCR/ViewDistanceTweaks/" + currentVersion() + " (modrinth.com/plugin/viewdistancetweaks)";
    }

    /** Positive if {@code a} is newer than {@code b}; a pre-release ranks below its release. */
    public static int compareVersions(String a, String b) {
        if (a == null || b == null) return 0;
        return Versions.compare(a, b);
    }
}
