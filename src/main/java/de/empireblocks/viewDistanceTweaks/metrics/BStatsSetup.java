package de.empireblocks.viewDistanceTweaks.metrics;

import de.empireblocks.viewDistanceTweaks.config.VdtConfig;
import de.empireblocks.viewDistanceTweaks.engine.DistanceEngine;
import de.empireblocks.viewDistanceTweaks.engine.MsptTracker;
import org.bstats.bukkit.Metrics;
import org.bstats.charts.DrilldownPie;
import org.bstats.charts.SimplePie;
import org.bstats.charts.SingleLineChart;
import org.bukkit.Bukkit;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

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

            // Autoupdater an oder aus
            metrics.addCustomChart(new SimplePie("auto_update_enabled",
                    () -> config.autoUpdateEnabled ? "Enabled" : "Disabled"));

            // Current average MSPT (rounded)
            metrics.addCustomChart(new SingleLineChart("average_mspt",
                    () -> (int) Math.round(msptTracker.getAverageMspt())));

            // MSPT in Stufen, damit einzelne Ausreißer die Verteilung nicht verzerren
            metrics.addCustomChart(new SimplePie("mspt_range", () -> {
                double mspt = msptTracker.getAverageMspt();
                if (mspt < 20) return "Under 20 ms";
                if (mspt < 40) return "20 to 40 ms";
                if (mspt < 50) return "40 to 50 ms";
                return "Over 50 ms";
            }));

            // How often revert-increase-if-overloaded fires - a high count signals the
            // configured thresholds/step sizes are too aggressive for this server.
            metrics.addCustomChart(new SingleLineChart("revert_increase_events",
                    engine::getAndResetRevertEventCount));

            // bStats' own "Operating System" chart drills down on os.version, which on
            // Linux is the kernel string - so 90% of servers scatter across ~94 entries
            // like "6.8.0-137-generic" and the chart says nothing, while Windows sits
            // tidily under "Windows 11". That chart is built by bStats and cannot be
            // changed from here, so this puts a readable one beside it: the kernel series
            // is what actually distinguishes one Linux server from another, the rest of
            // the string is a build number.
            metrics.addCustomChart(new DrilldownPie("os_grouped", BStatsSetup::groupedOs));

            plugin.getLogger().info("bStats metrics enabled.");
        } catch (Exception e) {
            plugin.getLogger().warning("bStats could not be initialized: " + e.getMessage());
        }
    }

    /** This server's OS, as a one-entry drilldown: family on top, something readable below. */
    static Map<String, Map<String, Integer>> groupedOs() {
        String name    = System.getProperty("os.name", "Unknown");
        String version = System.getProperty("os.version", "");

        String family = name;
        String detail = (name + " " + version).trim();
        if (name.toLowerCase(Locale.ROOT).contains("linux")) {
            family = "Linux";
            detail = "Linux " + kernelSeries(version);
        }

        Map<String, Integer> inner = new HashMap<>();
        inner.put(detail, 1);
        Map<String, Map<String, Integer>> out = new HashMap<>();
        out.put(family, inner);
        return out;
    }

    /** "6.8.0-137-generic" to "6.8". */
    static String kernelSeries(String version) {
        if (version == null || version.isBlank()) return "unknown";
        Matcher m = Pattern.compile("^(\\d+)\\.(\\d+)").matcher(version);
        return m.find() ? m.group(1) + "." + m.group(2) : version;
    }
}
