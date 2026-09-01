package de.empireblocks.viewDistanceTweaks.integration;

import de.empireblocks.viewDistanceTweaks.config.VdtConfig;
import de.empireblocks.viewDistanceTweaks.engine.DistanceEngine;
import de.empireblocks.viewDistanceTweaks.engine.MsptTracker;
import de.empireblocks.worldmspttracker.api.WorldMsptSample;
import me.clip.placeholderapi.expansion.PlaceholderExpansion;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.World;
import org.bukkit.plugin.java.JavaPlugin;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

// Placeholders:
//   %viewdistancetweaks_mspt%
//   %viewdistancetweaks_tps%
//   %viewdistancetweaks_mspt_color%
//   %viewdistancetweaks_tps_color%
//   %viewdistancetweaks_mode%
//   %viewdistancetweaks_enabled%
//   %viewdistancetweaks_sim_distance%
//   %viewdistancetweaks_sim_distance_<world>%
//   %viewdistancetweaks_view_distance%
//   %viewdistancetweaks_view_distance_<world>%
//   %viewdistancetweaks_min_sim_distance_<world>%
//   %viewdistancetweaks_max_sim_distance_<world>%
//   %viewdistancetweaks_min_view_distance_<world>%
//   %viewdistancetweaks_max_view_distance_<world>%
//   %viewdistancetweaks_chunk_count%
//   %viewdistancetweaks_chunk_count_<world>%
//   %viewdistancetweaks_ticking_chunk_count%
//   %viewdistancetweaks_ticking_chunk_count_<world>%
//   %viewdistancetweaks_nonticking_chunk_count%
//   %viewdistancetweaks_nonticking_chunk_count_<world>%
//   %viewdistancetweaks_chunk_weight_<world>%
//   %viewdistancetweaks_mspt_stddev%
//   %viewdistancetweaks_mspt_stddev_color%
public final class VdtPlaceholderExpansion extends PlaceholderExpansion {

    private final JavaPlugin     plugin;
    private final VdtConfig      config;
    private final MsptTracker    msptTracker;
    private final DistanceEngine engine;

    public VdtPlaceholderExpansion(JavaPlugin plugin, VdtConfig config, MsptTracker msptTracker, DistanceEngine engine) {
        this.plugin = plugin;
        this.config = config;
        this.msptTracker = msptTracker;
        this.engine = engine;
    }

    @Override public @NotNull String getIdentifier() { return "viewdistancetweaks"; }
    // FIX: this said "EmpireBlocks" — a leftover from the package name — while plugin.yml
    // names LucasTHCR. /papi info viewdistancetweaks showed the wrong person as the author.
    @Override public @NotNull String getAuthor()     { return "LucasTHCR"; }
    @Override public @NotNull String getVersion()    { return plugin.getDescription().getVersion(); }
    @Override public boolean persist()               { return true; }

    @Override
    public @Nullable String onRequest(OfflinePlayer player, @NotNull String params) {
        String p = params.toLowerCase();

        // Global values
        if (p.equals("mspt"))    return String.format("%.2f", msptTracker.getAverageMspt());
        if (p.equals("tps"))     return String.format("%.2f", msptTracker.getTps());
        if (p.equals("mode"))    return config.adjustmentMode;
        if (p.equals("enabled")) return String.valueOf(config.pluginEnabled);
        if (p.equals("mspt_stddev")) return String.format("%.2f", msptTracker.getMsptStdDev());

        if (p.equals("mspt_color")) {
            double mspt = msptTracker.getAverageMspt();
            return mspt < config.increaseMsptThreshold ? "&a" : mspt < config.decreaseMsptThreshold ? "&e" : "&c";
        }
        if (p.equals("tps_color")) {
            double tps = msptTracker.getTps();
            return tps >= 19.0 ? "&a" : tps >= 15.0 ? "&e" : "&c";
        }
        if (p.equals("mspt_stddev_color")) {
            double stddev = msptTracker.getMsptStdDev();
            double threshold = config.msptVarianceThreshold;
            return stddev < threshold * 0.5 ? "&a" : stddev < threshold ? "&e" : "&c";
        }

        // First world as default
        World def = Bukkit.getWorlds().isEmpty() ? null : Bukkit.getWorlds().get(0);
        if (p.equals("sim_distance") || p.equals("simulation_distance"))
            return def == null ? "0" : String.valueOf(def.getSimulationDistance());
        if (p.equals("view_distance"))
            return def == null ? "0" : String.valueOf(def.getViewDistance());

        // Global chunk sums
        if (p.equals("chunk_count") || p.equals("global_chunk_count")) {
            int t = 0; for (World w : Bukkit.getWorlds()) { int[] c = engine.countChunks(w, config.getSettings(w.getName())); t += c[0] + c[1]; } return String.valueOf(t);
        }
        if (p.equals("ticking_chunk_count") || p.equals("global_tick_chunk_count")) {
            int t = 0; for (World w : Bukkit.getWorlds()) t += engine.countChunks(w, config.getSettings(w.getName()))[0]; return String.valueOf(t);
        }
        if (p.equals("nonticking_chunk_count") || p.equals("global_no_tick_chunk_count")) {
            int t = 0; for (World w : Bukkit.getWorlds()) t += engine.countChunks(w, config.getSettings(w.getName()))[1]; return String.valueOf(t);
        }

        // FEATURE: per-world-mspt — the figures behind %vdt_mspt% broken down per world, so
        // a scoreboard can name the world responsible instead of only showing that the
        // server as a whole is busy.
        if (p.equals("per_world_mspt_state")) return engine.perWorldMspt().describe();
        if (p.equals("worst_world")) {
            WorldMsptSample worst = engine.perWorldMspt().worstWorld();
            return worst == null ? "unknown" : worst.world().getName();
        }
        if (p.equals("worst_world_mspt")) {
            WorldMsptSample worst = engine.perWorldMspt().worstWorld();
            return worst == null ? "0.00" : String.format("%.2f", worst.mspt());
        }
        if (p.startsWith("world_mspt_share_")) {
            World w = Bukkit.getWorld(params.substring("world_mspt_share_".length()));
            if (w == null) return "unknown";
            double share = engine.perWorldMspt().shareOf(w);
            return share < 0 ? "unknown" : String.format("%.0f", share * 100.0);
        }
        if (p.startsWith("world_mspt_")) {
            World w = Bukkit.getWorld(params.substring("world_mspt_".length()));
            if (w == null) return "unknown";
            return String.format("%.2f", engine.perWorldMspt().rawMspt(w, msptTracker.getAverageMspt()));
        }

        // World-specific
        if (p.startsWith("sim_distance_") || p.startsWith("simulation_distance_")) {
            String prefix = p.startsWith("sim_") ? "sim_distance_" : "simulation_distance_";
            World w = Bukkit.getWorld(params.substring(prefix.length()));
            return w == null ? "unknown" : String.valueOf(w.getSimulationDistance());
        }
        if (p.startsWith("view_distance_")) {
            World w = Bukkit.getWorld(params.substring("view_distance_".length()));
            return w == null ? "unknown" : String.valueOf(w.getViewDistance());
        }
        if (p.startsWith("min_sim_distance_"))
            return String.valueOf(config.getSettings(params.substring("min_sim_distance_".length())).minSimDistance);
        if (p.startsWith("max_sim_distance_"))
            return String.valueOf(config.getSettings(params.substring("max_sim_distance_".length())).maxSimDistance);
        if (p.startsWith("min_view_distance_"))
            return String.valueOf(config.getSettings(params.substring("min_view_distance_".length())).minViewDistance);
        if (p.startsWith("max_view_distance_"))
            return String.valueOf(config.getSettings(params.substring("max_view_distance_".length())).maxViewDistance);
        if (p.startsWith("chunk_count_")) {
            World w = Bukkit.getWorld(params.substring("chunk_count_".length()));
            if (w == null) return "0";
            int[] c = engine.countChunks(w, config.getSettings(w.getName())); return String.valueOf(c[0] + c[1]);
        }
        if (p.startsWith("ticking_chunk_count_")) {
            World w = Bukkit.getWorld(params.substring("ticking_chunk_count_".length()));
            return w == null ? "0" : String.valueOf(engine.countChunks(w, config.getSettings(w.getName()))[0]);
        }
        if (p.startsWith("nonticking_chunk_count_")) {
            World w = Bukkit.getWorld(params.substring("nonticking_chunk_count_".length()));
            return w == null ? "0" : String.valueOf(engine.countChunks(w, config.getSettings(w.getName()))[1]);
        }
        if (p.startsWith("chunk_weight_"))
            return String.valueOf(config.getSettings(params.substring("chunk_weight_".length())).chunkWeight);

        return null;
    }
}
