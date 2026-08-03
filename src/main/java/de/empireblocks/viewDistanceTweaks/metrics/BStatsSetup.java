package de.empireblocks.viewDistanceTweaks.metrics;

import de.empireblocks.viewDistanceTweaks.config.VdtConfig;
import de.empireblocks.viewDistanceTweaks.engine.DistanceEngine;
import de.empireblocks.viewDistanceTweaks.engine.MsptTracker;
import org.bstats.bukkit.Metrics;
import org.bstats.charts.SimplePie;
import org.bstats.charts.SingleLineChart;
import org.bukkit.Bukkit;
import org.bukkit.plugin.java.JavaPlugin;

/** Registers the plugin's bStats custom charts. */
public final class BStatsSetup {

    private BStatsSetup() {}

    public static void setup(JavaPlugin plugin, int bstatsId, VdtConfig config, MsptTracker msptTracker, DistanceEngine engine) {
        try {
            Metrics metrics = new Metrics(plugin, bstatsId);

            // Which mode is in use?
            metrics.addCustomChart(new SimplePie("adjustment_mode",
                    () -> config.adjustmentMode));

            // How many worlds are being managed?
            metrics.addCustomChart(new SimplePie("world_count",
                    () -> String.valueOf(Bukkit.getWorlds().size())));

            // Is PAPI installed?
            metrics.addCustomChart(new SimplePie("placeholderapi_installed",
                    () -> Bukkit.getPluginManager().getPlugin("PlaceholderAPI") != null ? "Yes" : "No"));

            // Current average MSPT (rounded)
            metrics.addCustomChart(new SingleLineChart("average_mspt",
                    () -> (int) Math.round(msptTracker.getAverageMspt())));

            // How often revert-increase-if-overloaded fires — a high count signals the
            // configured thresholds/step sizes are too aggressive for this server.
            metrics.addCustomChart(new SingleLineChart("revert_increase_events",
                    engine::getAndResetRevertEventCount));

            plugin.getLogger().info("bStats metrics enabled.");
        } catch (Exception e) {
            plugin.getLogger().warning("bStats could not be initialized: " + e.getMessage());
        }
    }
}
