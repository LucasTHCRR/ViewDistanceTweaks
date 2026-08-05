package de.empireblocks.viewDistanceTweaks.config;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.logging.Logger;

// load() re-parses config.yml into this same instance, so nothing has to re-wire on /vdt reload
public final class VdtConfig {

    public boolean pluginEnabled;
    public String  adjustmentMode;
    public int     startDelay;
    public int     ticksPerCheck;
    public int     passedChecksForIncrease;
    public int     passedChecksForDecrease;
    public boolean logChanges;
    public boolean announceChangesInChat;
    public String  announceFormat;
    public boolean updateCheckerEnabled;

    // Proactive
    public int globalTickingChunkTarget;
    public int globalNonTickingChunkTarget;

    // Reactive
    public double  increaseMsptThreshold;
    public double  decreaseMsptThreshold;
    public boolean prioritizeSimulationDistance;
    public int     maxIncreaseStep;
    public int     maxDecreaseStep;
    public boolean revertIncreaseIfOverloaded;

    // MSPT tracker
    public int     msptCollectionPeriod;
    public boolean msptPredictionEnabled;
    public int     msptPredictionHistoryLength;
    public int     msptPredictionMinSamples;

    // MSPT variance (tick-to-tick stability, not just average)
    public boolean msptVarianceEnabled;
    public int     msptVarianceSampleWindow;
    public double  msptVarianceThreshold;
    public int     msptVarianceMinSamples;
    public boolean msptVarianceBlockIncrease;
    public double  msptVarianceMinAvgMspt;

    // Per-player fixed view distance (permission-based)
    public boolean perPlayerFixedViewEnabled;
    public String  perPlayerFixedViewPermPrefix;

    // Per-player fixed SIMULATION distance (permission-based) — same idea as the
    // fixed view distance above, but for Paper's Player#setSimulationDistance.
    public boolean perPlayerFixedSimEnabled;
    public String  perPlayerFixedSimPermPrefix;

    // What a world with zero players should be driven to in proactive mode:
    // "min" (default), "max" (pre-2.6 behavior) or "keep".
    public String emptyWorldTarget;

    // Startup grace period
    public boolean startupGraceEnabled;
    public int     startupGraceSim;
    public int     startupGraceView;
    public int     startupGraceDurationTicks;

    public final Map<String, WorldSettings> worldSettingsMap = new LinkedHashMap<>();

    public void load(FileConfiguration cfg, Logger logger) {
        pluginEnabled           = cfg.getBoolean("enabled", true);
        adjustmentMode          = cfg.getString("adjustment-mode", "mixed").toLowerCase();
        startDelay              = Math.max(cfg.getInt("start-delay", 2400), 0);
        // FIX: ticksPerCheck minimum 20 (1 second), otherwise division-by-zero in the prediction buffer
        ticksPerCheck           = Math.max(cfg.getInt("ticks-per-check", 600), 20);
        passedChecksForIncrease = Math.max(cfg.getInt("passed-checks-for-increase", 10), 1);
        passedChecksForDecrease = Math.max(cfg.getInt("passed-checks-for-decrease", 1), 1);
        logChanges              = cfg.getBoolean("log-changes", true);
        announceChangesInChat   = cfg.getBoolean("announce-changes-in-chat", false);
        announceFormat          = cfg.getString("announce-format",
                "&7[VDT] &f{world}: Sim &e{oldSim}&7→&a{newSim} &f| View &e{oldView}&7→&a{newView}");
        updateCheckerEnabled    = cfg.getBoolean("update-checker", true);

        globalTickingChunkTarget    = cfg.getInt("proactive-mode-settings.global-ticking-chunk-count-target", 5780);
        globalNonTickingChunkTarget = cfg.getInt("proactive-mode-settings.global-non-ticking-chunk-count-target", 6720);

        increaseMsptThreshold = cfg.getDouble("reactive-mode-settings.increase-mspt-threshold", 40.0);
        decreaseMsptThreshold = cfg.getDouble("reactive-mode-settings.decrease-mspt-threshold", 47.0);
        prioritizeSimulationDistance = cfg.getBoolean("reactive-mode-settings.prioritize-simulation-distance", false);
        maxIncreaseStep = Math.max(cfg.getInt("reactive-mode-settings.max-increase-step", 1), 1);
        // FIX: default max-decrease-step 3 -> 1 (was too aggressive, drops distance too fast per check)
        maxDecreaseStep = Math.max(cfg.getInt("reactive-mode-settings.max-decrease-step", 1), 1);
        revertIncreaseIfOverloaded = cfg.getBoolean("reactive-mode-settings.revert-increase-if-overloaded", true);

        // FIX: minimum 1 to avoid division-by-zero
        msptCollectionPeriod        = Math.max(cfg.getInt("reactive-mode-settings.mspt-tracker-settings.collection-period", 1200), 1);
        msptPredictionEnabled       = cfg.getBoolean("reactive-mode-settings.mspt-tracker-settings.mspt-prediction.enabled", true);
        msptPredictionHistoryLength = Math.max(cfg.getInt("reactive-mode-settings.mspt-tracker-settings.mspt-prediction.history-length", 30), 1);
        msptPredictionMinSamples    = Math.max(cfg.getInt("reactive-mode-settings.mspt-tracker-settings.mspt-prediction.min-samples", 5), 2);

        // MSPT variance (tick-to-tick stability)
        msptVarianceEnabled       = cfg.getBoolean("reactive-mode-settings.mspt-tracker-settings.mspt-variance.enabled", true);
        // Paper's getTickTimes() ring buffer holds at most 100 samples — clamp to that.
        msptVarianceSampleWindow  = Math.min(Math.max(cfg.getInt("reactive-mode-settings.mspt-tracker-settings.mspt-variance.sample-window", 100), 2), 100);
        msptVarianceThreshold     = Math.max(cfg.getDouble("reactive-mode-settings.mspt-tracker-settings.mspt-variance.variance-threshold", 8.0), 0.0);
        msptVarianceMinSamples    = Math.max(cfg.getInt("reactive-mode-settings.mspt-tracker-settings.mspt-variance.min-samples", 20), 2);
        msptVarianceBlockIncrease = cfg.getBoolean("reactive-mode-settings.mspt-tracker-settings.mspt-variance.block-increase-on-high-variance", true);
        // FIX: stddev is symmetric — it measures spread around the mean regardless of
        // direction, so "high variance" alone doesn't mean the server is struggling.
        // Bouncing between e.g. 4ms and 18ms trips the same threshold as bouncing between
        // 40ms and 55ms. Only treat variance as overload once the average MSPT itself is
        // at least this high, so a smooth-but-low-load server with occasional harmless
        // spikes doesn't get treated the same as one that's actually under load.
        msptVarianceMinAvgMspt = Math.max(cfg.getDouble("reactive-mode-settings.mspt-tracker-settings.mspt-variance.min-avg-mspt-to-trigger", 25.0), 0.0);

        // Per-player fixed view distance
        perPlayerFixedViewEnabled    = cfg.getBoolean("per-player-fixed-view-distance.enabled", false);
        // FIX: normalize to lowercase — Bukkit stores every permission node lowercased, so a
        // prefix configured with capitals (e.g. "ViewDistanceTweaks.fixed.") matched nothing.
        // Trailing whitespace from the YAML would break the prefix match the same way.
        perPlayerFixedViewPermPrefix = cfg.getString("per-player-fixed-view-distance.permission-prefix", "viewdistancetweaks.fixed.")
                .trim().toLowerCase(Locale.ROOT);
        if (perPlayerFixedViewPermPrefix.isEmpty()) perPlayerFixedViewPermPrefix = "viewdistancetweaks.fixed.";
        if (!perPlayerFixedViewPermPrefix.endsWith(".")) perPlayerFixedViewPermPrefix += ".";

        // Per-player fixed simulation distance — same normalization rules as the view prefix.
        perPlayerFixedSimEnabled    = cfg.getBoolean("per-player-fixed-simulation-distance.enabled", false);
        perPlayerFixedSimPermPrefix = cfg.getString("per-player-fixed-simulation-distance.permission-prefix", "viewdistancetweaks.simfixed.")
                .trim().toLowerCase(Locale.ROOT);
        if (perPlayerFixedSimPermPrefix.isEmpty()) perPlayerFixedSimPermPrefix = "viewdistancetweaks.simfixed.";
        if (!perPlayerFixedSimPermPrefix.endsWith(".")) perPlayerFixedSimPermPrefix += ".";

        // Empty-world behavior in proactive mode.
        emptyWorldTarget = cfg.getString("proactive-mode-settings.empty-world-target", "min")
                .trim().toLowerCase(Locale.ROOT);

        // Startup grace
        startupGraceEnabled       = cfg.getBoolean("startup-grace.enabled", false);
        // FIX: grace sim must never exceed grace view (view >= sim invariant, same rule as everywhere else)
        startupGraceSim           = Math.max(cfg.getInt("startup-grace.simulation-distance", 4), 2);
        startupGraceView          = Math.max(cfg.getInt("startup-grace.view-distance", 6), startupGraceSim);
        startupGraceDurationTicks = Math.max(cfg.getInt("startup-grace.duration-ticks", 6000), 20);

        // World settings
        worldSettingsMap.clear();
        ConfigurationSection ws = cfg.getConfigurationSection("world-settings");
        if (ws != null) {
            for (String key : ws.getKeys(false)) {
                ConfigurationSection sec = ws.getConfigurationSection(key);
                if (sec == null) continue;
                WorldSettings s = new WorldSettings();
                s.excludeSimulation       = sec.getBoolean("simulation-distance.exclude", false);
                s.minSimDistance          = Math.max(sec.getInt("simulation-distance.min-simulation-distance", 4), 2);
                s.maxSimDistance          = Math.max(sec.getInt("simulation-distance.max-simulation-distance", 12), s.minSimDistance);
                s.excludeView             = sec.getBoolean("view-distance.exclude", false);
                s.minViewDistance         = Math.max(sec.getInt("view-distance.min-view-distance", 6), 2);
                s.maxViewDistance         = Math.max(sec.getInt("view-distance.max-view-distance", 16), s.minViewDistance);
                s.chunkWeight             = Math.max(sec.getDouble("chunk-weight", 1.0), 0.0);
                s.neverReduceBelowPlayers = sec.getBoolean("never-reduce-below-players", false);
                s.priorityWorld           = sec.getBoolean("priority-world", false);
                // Optional per-world check interval override. -1 (absent/<=0) means
                // "inherit the global ticks-per-check" — see DistanceEngine's tick dispatcher.
                int rawTicksPerCheck = sec.getInt("ticks-per-check", -1);
                s.ticksPerCheck = rawTicksPerCheck <= 0 ? -1 : Math.max(rawTicksPerCheck, 20);
                worldSettingsMap.put(key, s);
            }
        }

        if (!worldSettingsMap.containsKey("default")) {
            worldSettingsMap.put("default", new WorldSettings());
        }

        validate(logger);
    }

    // Catches config mistakes that aren't simply clamped to a safe value elsewhere,
    // so admins get a clear warning instead of silently-wrong behavior.
    private void validate(Logger logger) {
        if (!adjustmentMode.equals("proactive") && !adjustmentMode.equals("reactive") && !adjustmentMode.equals("mixed")) {
            logger.warning("Unknown adjustment-mode '" + adjustmentMode + "' — falling back to 'mixed'. Valid values: proactive, reactive, mixed.");
            adjustmentMode = "mixed";
        }
        if (!emptyWorldTarget.equals("min") && !emptyWorldTarget.equals("max") && !emptyWorldTarget.equals("keep")) {
            logger.warning("Unknown proactive-mode-settings.empty-world-target '" + emptyWorldTarget
                    + "' — falling back to 'min'. Valid values: min, max, keep.");
            emptyWorldTarget = "min";
        }
        if (perPlayerFixedViewEnabled && perPlayerFixedSimEnabled
                && perPlayerFixedViewPermPrefix.equals(perPlayerFixedSimPermPrefix)) {
            logger.warning("per-player-fixed-view-distance and per-player-fixed-simulation-distance use the same "
                    + "permission-prefix ('" + perPlayerFixedViewPermPrefix + "') — every permission would set BOTH "
                    + "values. Give them different prefixes.");
        }
        if (increaseMsptThreshold >= decreaseMsptThreshold) {
            logger.warning(String.format(
                    "increase-mspt-threshold (%.1f) should be lower than decrease-mspt-threshold (%.1f) — "
                            + "otherwise increase/decrease conditions can conflict or leave a dead zone.",
                    increaseMsptThreshold, decreaseMsptThreshold));
        }
        if (msptVarianceEnabled && msptVarianceMinSamples > msptVarianceSampleWindow) {
            logger.warning("mspt-variance.min-samples (" + msptVarianceMinSamples + ") is greater than sample-window ("
                    + msptVarianceSampleWindow + ") — variance will never have enough samples to trigger.");
        }
        for (Map.Entry<String, WorldSettings> entry : worldSettingsMap.entrySet()) {
            WorldSettings s = entry.getValue();
            if (!s.excludeView && !s.excludeSimulation && s.maxViewDistance < s.minSimDistance) {
                logger.warning("world-settings." + entry.getKey() + ": max-view-distance (" + s.maxViewDistance
                        + ") is lower than min-simulation-distance (" + s.minSimDistance
                        + ") — view distance will be forced down to match simulation distance, wasting the configured simulation-distance capacity.");
            }
        }
    }

    // just stages the preset's values into cfg, caller still has to save + reload
    public void applyPreset(FileConfiguration cfg, Map<String, Object> preset) {
        for (Map.Entry<String, Object> entry : preset.entrySet()) {
            cfg.set(entry.getKey(), entry.getValue());
        }
    }

    public WorldSettings getSettings(String worldName) {
        WorldSettings s = worldSettingsMap.get(worldName);
        if (s != null) return s;
        // FIX: only allocate a fallback WorldSettings if "default" is somehow missing
        // (load() always inserts one, so this is just a safety net)
        return worldSettingsMap.computeIfAbsent("default", k -> new WorldSettings());
    }
}
