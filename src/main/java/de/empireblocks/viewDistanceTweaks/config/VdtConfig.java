package de.empireblocks.viewDistanceTweaks.config;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;

import java.util.LinkedHashMap;
import java.util.List;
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

    // Idle pre-generation: builds terrain ahead of time so players never wait for it
    public boolean pregenEnabled;
    public boolean pregenAutoStart;
    public String  pregenAutoWorld;
    public int     pregenAutoRadius;
    public int     pregenMaxRadius;
    public int     pregenChunksPerBatch;
    public int     pregenTickInterval;
    public double  pregenPauseAboveMspt;
    public double  pregenMinFreeMemoryPercent;
    public boolean pregenPauseWithPlayers;
    public boolean pregenRespectWorldBorder;

    // Predictive pre-loading: loads chunks along a fast-moving player's path
    public boolean preloadEnabled;
    public int     preloadTickInterval;
    public double  preloadMinSpeed;
    public int     preloadLookaheadChunks;
    public int     preloadMaxChunksPerCycle;
    public double  preloadPauseAboveMspt;
    public boolean preloadBlendLookDirection;
    public boolean preloadAllowGeneration;

    // Auto-update: downloads a newer release into Bukkit's update folder, applied on restart
    public boolean      autoUpdateEnabled;
    public boolean      autoUpdateRequireMatchingGameVersion;
    public List<String> autoUpdateAcceptedTypes;

    // Proactive
    public int globalTickingChunkTarget;
    public int globalNonTickingChunkTarget;

    // Reactive
    public double  increaseMsptThreshold;
    public double  decreaseMsptThreshold;

    // Per-world MSPT attribution (see PerWorldMsptTracker)
    public boolean perWorldMsptEnabled;
    public int     perWorldMsptSampleInterval;
    public boolean perWorldMsptPreferExact;
    public double  perWorldMsptMinFactor;
    public double  perWorldMsptMaxFactor;
    public boolean perWorldMsptLogAttribution;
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

    // Per-player fixed SIMULATION distance (permission-based) - same idea as the
    // fixed view distance above, but for Paper's Player#setSimulationDistance.
    public boolean perPlayerFixedSimEnabled;
    public String  perPlayerFixedSimPermPrefix;

    // What a world with zero players should be driven to in proactive mode:
    // "min" (default), "max" (pre-2.6 behavior) or "keep".
    public String emptyWorldTarget;

    // AFK player throttling
    public boolean afkThrottleEnabled;
    public int     afkTimeMinutes;
    public int     afkSimDistance;
    public int     afkViewDistance;
    public boolean afkUseEssentials;

    // Ping throttling
    public boolean pingThrottleEnabled;
    public int     pingThresholdMs;
    public int     pingChecksBeforeThrottle;
    public int     pingSimDistance;
    public int     pingViewDistance;

    // Chunk generation safeguard
    public boolean chunkGenSafeguardEnabled;
    public int     chunkGenPerSecondThreshold;
    public boolean chunkGenLockIncrease;
    public int     chunkGenEmergencyViewDistance;

    // Density-based (cluster) scaling
    public boolean densityScalingEnabled;
    public int     densityClusterRadius;
    public int     densityClusterPlayerThreshold;
    public int     densityMaxBonus;

    // Emergency relief (weather / daylight cycle)
    public boolean reliefEnabled;
    public boolean reliefClearWeather;
    public boolean reliefFreezeTime;
    public double  reliefRecoverMspt;

    // Memory safeguard
    public boolean memorySafeguardEnabled;
    public double  memoryMinFreePercent;

    // Chunk complexity weighting
    public boolean               complexityWeightingEnabled;
    public int                   complexitySampleChunks;
    public double                complexityDefaultWeight;
    public Map<String, Double>   complexityWeights = new LinkedHashMap<>();

    // Named profiles that overlay selected values. profiles.<name>.<key> = value
    public String                            activeProfile = "normal";
    public Map<String, Map<String, Object>>  profiles      = new LinkedHashMap<>();

    // Hard cap applied by the active profile (-1 = none). Applied after every other rule.
    public int profileMaxViewCap = -1;
    public int profileMaxSimCap  = -1;

    // Startup grace period
    public boolean startupGraceEnabled;
    public int     startupGraceSim;
    public int     startupGraceView;
    public int     startupGraceDurationTicks;

    public final Map<String, WorldSettings> worldSettingsMap = new LinkedHashMap<>();

    /**
     * Built-in surcharges per tile entity, mirroring the shipped config.yml.
     *
     * Kept here as well as in the file for the reason every other option has a fallback:
     * a key missing from someone's config has to mean the documented default, not a
     * feature that runs and does nothing.
     */
    private static final Map<String, Double> DEFAULT_COMPLEXITY_WEIGHTS = Map.ofEntries(
            Map.entry("HOPPER", 0.5),        Map.entry("SPAWNER", 2.0),
            Map.entry("CHEST", 0.05),        Map.entry("TRAPPED_CHEST", 0.05),
            Map.entry("BARREL", 0.05),       Map.entry("FURNACE", 0.1),
            Map.entry("BLAST_FURNACE", 0.1), Map.entry("SMOKER", 0.1),
            Map.entry("BREWING_STAND", 0.1), Map.entry("BEACON", 0.5),
            Map.entry("CONDUIT", 0.5),       Map.entry("PISTON", 0.1),
            Map.entry("STICKY_PISTON", 0.1));

    public void load(FileConfiguration cfg, Logger logger) {
        pluginEnabled           = cfg.getBoolean("enabled", true);
        adjustmentMode          = readAdjustmentMode(cfg);
        startDelay              = Math.max(cfg.getInt("start-delay", 2400), 0);
        // FIX: ticksPerCheck minimum 20 (1 second), otherwise division-by-zero in the prediction buffer
        ticksPerCheck           = Math.max(cfg.getInt("ticks-per-check", 600), 20);
        passedChecksForIncrease = Math.max(cfg.getInt("passed-checks-for-increase", 3), 1);
        passedChecksForDecrease = Math.max(cfg.getInt("passed-checks-for-decrease", 1), 1);
        logChanges              = cfg.getBoolean("log-changes", true);
        announceChangesInChat   = cfg.getBoolean("announce-changes-in-chat", false);
        announceFormat          = cfg.getString("announce-format",
                "&7[VDT] &f{world}: Sim &e{oldSim}&7→&a{newSim} &f| View &e{oldView}&7→&a{newView}");
        // "update-checker" was renamed to "update-notify" in 2.8.3 because it says what it
        // does: it tells you, it does not install anything. The old key is still read as a
        // fallback - dropping it would silently switch notifications back ON for everyone
        // who had deliberately turned them off.
        updateCheckerEnabled    = cfg.getBoolean("update-notify", cfg.getBoolean("update-checker", true));

        // Off by default: installing a new version unattended is a decision an admin should
        // make deliberately, not inherit from a default.
        autoUpdateEnabled = cfg.getBoolean("auto-update.enabled", false);

        pregenEnabled              = cfg.getBoolean("idle-pregeneration.enabled", false);
        pregenAutoStart            = cfg.getBoolean("idle-pregeneration.start-when-empty", true);
        pregenAutoWorld            = cfg.getString("idle-pregeneration.world", "");
        pregenAutoRadius           = Math.max(cfg.getInt("idle-pregeneration.radius", 250), 1);
        pregenMaxRadius            = Math.max(cfg.getInt("idle-pregeneration.max-radius", 5000), 1);
        pregenChunksPerBatch       = Math.max(cfg.getInt("idle-pregeneration.chunks-per-batch", 4), 1);
        pregenTickInterval         = Math.max(cfg.getInt("idle-pregeneration.tick-interval", 5), 1);
        pregenPauseAboveMspt       = cfg.getDouble("idle-pregeneration.pause-above-mspt", 35.0);
        pregenMinFreeMemoryPercent = cfg.getDouble("idle-pregeneration.min-free-memory-percent", 30.0);
        pregenPauseWithPlayers     = cfg.getBoolean("idle-pregeneration.pause-when-players-online", true);
        pregenRespectWorldBorder   = cfg.getBoolean("idle-pregeneration.respect-world-border", true);

        preloadEnabled            = cfg.getBoolean("predictive-preloading.enabled", false);
        preloadTickInterval       = Math.max(cfg.getInt("predictive-preloading.tick-interval", 10), 1);
        preloadMinSpeed           = cfg.getDouble("predictive-preloading.min-speed-blocks-per-tick", 0.8);
        preloadLookaheadChunks    = Math.max(cfg.getInt("predictive-preloading.lookahead-chunks", 4), 1);
        preloadMaxChunksPerCycle  = Math.max(cfg.getInt("predictive-preloading.max-chunks-per-cycle", 8), 1);
        preloadPauseAboveMspt     = cfg.getDouble("predictive-preloading.pause-above-mspt", 40.0);
        preloadBlendLookDirection = cfg.getBoolean("predictive-preloading.blend-look-direction", false);
        preloadAllowGeneration    = cfg.getBoolean("predictive-preloading.allow-generation", false);
        autoUpdateRequireMatchingGameVersion =
                cfg.getBoolean("auto-update.require-matching-game-version", true);
        // Lower-cased once here so the hot path can compare against Modrinth's value directly.
        List<String> types = cfg.getStringList("auto-update.accepted-release-types");
        if (types.isEmpty()) types = List.of("release");
        autoUpdateAcceptedTypes = types.stream().map(s -> s.toLowerCase(Locale.ROOT)).toList();

        globalTickingChunkTarget    = cfg.getInt("proactive-mode-settings.global-ticking-chunk-count-target", 5780);
        globalNonTickingChunkTarget = cfg.getInt("proactive-mode-settings.global-non-ticking-chunk-count-target", 6720);

        increaseMsptThreshold = cfg.getDouble("reactive-mode-settings.increase-mspt-threshold", 40.0);
        decreaseMsptThreshold = cfg.getDouble("reactive-mode-settings.decrease-mspt-threshold", 47.0);
        prioritizeSimulationDistance = cfg.getBoolean("reactive-mode-settings.prioritize-simulation-distance", false);
        maxIncreaseStep = Math.max(cfg.getInt("reactive-mode-settings.max-increase-step", 2), 1);
        // FIX: default max-decrease-step 3 -> 1 (was too aggressive, drops distance too fast per check)
        maxDecreaseStep = Math.max(cfg.getInt("reactive-mode-settings.max-decrease-step", 4), 1);
        revertIncreaseIfOverloaded = cfg.getBoolean("reactive-mode-settings.revert-increase-if-overloaded", true);

        // FIX: minimum 1 to avoid division-by-zero
        msptCollectionPeriod        = Math.max(cfg.getInt("reactive-mode-settings.mspt-tracker-settings.collection-period", 1200), 1);
        msptPredictionEnabled       = cfg.getBoolean("reactive-mode-settings.mspt-tracker-settings.mspt-prediction.enabled", true);
        msptPredictionHistoryLength = Math.max(cfg.getInt("reactive-mode-settings.mspt-tracker-settings.mspt-prediction.history-length", 30), 1);
        msptPredictionMinSamples    = Math.max(cfg.getInt("reactive-mode-settings.mspt-tracker-settings.mspt-prediction.min-samples", 5), 2);

        // MSPT variance (tick-to-tick stability)
        msptVarianceEnabled       = cfg.getBoolean("reactive-mode-settings.mspt-tracker-settings.mspt-variance.enabled", true);
        // Paper's getTickTimes() ring buffer holds at most 100 samples - clamp to that.
        msptVarianceSampleWindow  = Math.min(Math.max(cfg.getInt("reactive-mode-settings.mspt-tracker-settings.mspt-variance.sample-window", 100), 2), 100);
        msptVarianceThreshold     = Math.max(cfg.getDouble("reactive-mode-settings.mspt-tracker-settings.mspt-variance.variance-threshold", 8.0), 0.0);
        msptVarianceMinSamples    = Math.max(cfg.getInt("reactive-mode-settings.mspt-tracker-settings.mspt-variance.min-samples", 20), 2);
        msptVarianceBlockIncrease = cfg.getBoolean("reactive-mode-settings.mspt-tracker-settings.mspt-variance.block-increase-on-high-variance", true);
        // FIX: stddev is symmetric - it measures spread around the mean regardless of
        // direction, so "high variance" alone doesn't mean the server is struggling.
        // Bouncing between e.g. 4ms and 18ms trips the same threshold as bouncing between
        // 40ms and 55ms. Only treat variance as overload once the average MSPT itself is
        // at least this high, so a smooth-but-low-load server with occasional harmless
        // spikes doesn't get treated the same as one that's actually under load.
        msptVarianceMinAvgMspt = Math.max(cfg.getDouble("reactive-mode-settings.mspt-tracker-settings.mspt-variance.min-avg-mspt-to-trigger", 25.0), 0.0);

        // Per-world MSPT. Off by default: it changes which world gets throttled first, and
        // that is a behaviour change existing installs should opt into rather than inherit
        // from an update.
        perWorldMsptEnabled        = cfg.getBoolean("per-world-mspt.enabled", false);
        perWorldMsptSampleInterval = Math.max(cfg.getInt("per-world-mspt.sample-interval", 20), 1);
        perWorldMsptPreferExact    = cfg.getBoolean("per-world-mspt.prefer-exact-source", true);
        // Clamped so a misconfigured pair can never invert. min > max would otherwise make
        // Math.max(min, Math.min(max, f)) return min for every input, pinning every world to
        // the same factor and silently disabling the feature it looks like it configures.
        perWorldMsptMinFactor      = Math.max(cfg.getDouble("per-world-mspt.min-attribution-factor", 0.5), 0.0);
        perWorldMsptMaxFactor      = Math.max(cfg.getDouble("per-world-mspt.max-attribution-factor", 2.0),
                                              perWorldMsptMinFactor);
        perWorldMsptLogAttribution = cfg.getBoolean("per-world-mspt.log-attribution", false);

        // Per-player fixed view distance
        perPlayerFixedViewEnabled    = cfg.getBoolean("per-player-fixed-view-distance.enabled", false);
        // FIX: normalize to lowercase - Bukkit stores every permission node lowercased, so a
        // prefix configured with capitals (e.g. "ViewDistanceTweaks.fixed.") matched nothing.
        // Trailing whitespace from the YAML would break the prefix match the same way.
        perPlayerFixedViewPermPrefix = cfg.getString("per-player-fixed-view-distance.permission-prefix", "viewdistancetweaks.fixed.")
                .trim().toLowerCase(Locale.ROOT);
        if (perPlayerFixedViewPermPrefix.isEmpty()) perPlayerFixedViewPermPrefix = "viewdistancetweaks.fixed.";
        if (!perPlayerFixedViewPermPrefix.endsWith(".")) perPlayerFixedViewPermPrefix += ".";

        // Per-player fixed simulation distance - same normalization rules as the view prefix.
        perPlayerFixedSimEnabled    = cfg.getBoolean("per-player-fixed-simulation-distance.enabled", false);
        perPlayerFixedSimPermPrefix = cfg.getString("per-player-fixed-simulation-distance.permission-prefix", "viewdistancetweaks.simfixed.")
                .trim().toLowerCase(Locale.ROOT);
        if (perPlayerFixedSimPermPrefix.isEmpty()) perPlayerFixedSimPermPrefix = "viewdistancetweaks.simfixed.";
        if (!perPlayerFixedSimPermPrefix.endsWith(".")) perPlayerFixedSimPermPrefix += ".";

        // Empty-world behavior in proactive mode.
        emptyWorldTarget = cfg.getString("proactive-mode-settings.empty-world-target", "min")
                .trim().toLowerCase(Locale.ROOT);

        // FEATURE: afk-player-throttling - an idle player at spawn doesn't need the same
        // distances as someone flying an elytra. Frees chunk budget for active players.
        afkThrottleEnabled = cfg.getBoolean("afk-player-throttling.enabled", false);
        afkTimeMinutes     = Math.max(cfg.getInt("afk-player-throttling.afk-time-minutes", 5), 1);
        afkSimDistance     = clampDistance(cfg.getInt("afk-player-throttling.afk-simulation-distance", 4));
        afkViewDistance    = Math.max(clampDistance(cfg.getInt("afk-player-throttling.afk-view-distance", 6)), afkSimDistance);
        afkUseEssentials   = cfg.getBoolean("afk-player-throttling.use-essentials-if-present", true);

        // FEATURE: ping-throttling - same idea as afk-player-throttling, triggered by a bad
        // connection instead of an idle one. A single lag spike does not count; the reading
        // has to hold for checks-before-throttle consecutive samples first (see PingTracker).
        pingThrottleEnabled      = cfg.getBoolean("ping-throttling.enabled", false);
        pingThresholdMs          = Math.max(cfg.getInt("ping-throttling.ping-threshold-ms", 200), 0);
        pingChecksBeforeThrottle = Math.max(cfg.getInt("ping-throttling.checks-before-throttle", 3), 1);
        pingSimDistance          = clampDistance(cfg.getInt("ping-throttling.ping-simulation-distance", 4));
        pingViewDistance         = Math.max(clampDistance(cfg.getInt("ping-throttling.ping-view-distance", 6)), pingSimDistance);

        // FEATURE: chunk-generation-safeguard - mspt-variance notices the stutter that
        // terrain generation causes but not the cause. Counting genuinely NEW chunks
        // lets us react to the cause directly instead of to its symptom.
        chunkGenSafeguardEnabled      = cfg.getBoolean("chunk-generation-safeguard.enabled", false);
        chunkGenPerSecondThreshold    = Math.max(cfg.getInt("chunk-generation-safeguard.chunks-per-second-threshold", 15), 1);
        chunkGenLockIncrease          = cfg.getBoolean("chunk-generation-safeguard.lock-increase-during-gen", true);
        chunkGenEmergencyViewDistance = cfg.getInt("chunk-generation-safeguard.emergency-view-distance", -1);
        if (chunkGenEmergencyViewDistance > 0) chunkGenEmergencyViewDistance = clampDistance(chunkGenEmergencyViewDistance);

        // FEATURE: density-based-scaling - 20 players standing together load largely the
        // SAME chunks, 20 scattered players do not. The flat (2d+1)^2 * players formula
        // can't tell those apart and under-estimates what a clustered world can afford.
        densityScalingEnabled         = cfg.getBoolean("density-based-scaling.enabled", false);
        densityClusterRadius          = Math.max(cfg.getInt("density-based-scaling.cluster-radius", 8), 1);
        densityClusterPlayerThreshold = Math.max(cfg.getInt("density-based-scaling.cluster-player-threshold", 5), 2);
        densityMaxBonus               = Math.max(cfg.getInt("density-based-scaling.max-bonus", 4), 0);

        // FEATURE: emergency-relief - last resort before the server gives up: once a world
        // sits at its minimum distance and is STILL overloaded, there is nothing left to
        // take away from distances, so shed weather and daylight-cycle load instead.
        reliefEnabled      = cfg.getBoolean("emergency-relief.enabled", false);
        reliefClearWeather = cfg.getBoolean("emergency-relief.clear-weather", true);
        reliefFreezeTime   = cfg.getBoolean("emergency-relief.freeze-time", true);
        reliefRecoverMspt  = cfg.getDouble("emergency-relief.recover-below-mspt", 40.0);

        // FEATURE: memory-safeguard - distances fill the heap with loaded chunks. A server
        // can sit at a perfect 20ms MSPT and still be one increase away from GC death.
        memorySafeguardEnabled = cfg.getBoolean("memory-safeguard.enabled", true);
        memoryMinFreePercent   = Math.min(Math.max(cfg.getDouble("memory-safeguard.min-free-percent", 15.0), 0.0), 95.0);

        // FEATURE: complexity-weighting - an ocean chunk costs almost nothing, a chunk with
        // 500 hoppers melts the server. Weigh chunks by their tile entities instead of
        // counting them all the same.
        complexityWeightingEnabled = cfg.getBoolean("proactive-mode-settings.use-complexity-weighting", false);
        complexitySampleChunks     = Math.max(cfg.getInt("proactive-mode-settings.complexity-sample-chunks", 40), 1);
        complexityDefaultWeight    = Math.max(cfg.getDouble("proactive-mode-settings.complexity-default-weight", 1.0), 0.0);
        complexityWeights.clear();
        ConfigurationSection cw = cfg.getConfigurationSection("proactive-mode-settings.complexity-weights");
        if (cw != null) {
            for (String key : cw.getKeys(false)) {
                complexityWeights.put(key.trim().toUpperCase(Locale.ROOT), Math.max(cw.getDouble(key), 0.0));
            }
        } else {
            // FIX: this was the one option in the plugin with no built-in fallback. Every
            // other key means "use the documented default" when it is absent; this one meant
            // "no surcharges at all", which is not a degraded feature but a disabled one:
            // with an empty map every chunk weighs complexity-default-weight, every world's
            // multiplier comes out 1.0, and use-complexity-weighting changes nothing while
            // reporting 1.00x in /vdt status --weight. Any config.yml written before the
            // block existed was in exactly that state.
            //
            // Only when the section is ABSENT. A section the admin has deliberately emptied
            // is an answer, and overriding it would be the plugin arguing with them.
            complexityWeights.putAll(DEFAULT_COMPLEXITY_WEIGHTS);
        }

        // FEATURE: profiles - swap a handful of values wholesale for events/peak hours.
        profiles.clear();
        ConfigurationSection profileSection = cfg.getConfigurationSection("profiles");
        if (profileSection != null) {
            for (String name : profileSection.getKeys(false)) {
                ConfigurationSection p = profileSection.getConfigurationSection(name);
                if (p == null) continue;
                Map<String, Object> values = new LinkedHashMap<>();
                for (String key : p.getKeys(true)) {
                    if (p.isConfigurationSection(key)) continue;
                    values.put(key, p.get(key));
                }
                profiles.put(name.toLowerCase(Locale.ROOT), values);
            }
        }

        // Startup grace
        startupGraceEnabled       = cfg.getBoolean("startup-grace.enabled", false);
        // FIX: grace sim must never exceed grace view (view >= sim invariant, same rule as everywhere else)
        startupGraceSim           = clampDistance(cfg.getInt("startup-grace.simulation-distance", 4));
        startupGraceView          = Math.max(clampDistance(cfg.getInt("startup-grace.view-distance", 6)), startupGraceSim);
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
                // FIX: only the lower bound was enforced, so a per-world max-view-distance
                // above 32 was handed straight to World#setViewDistance, which throws - from
                // inside the check cycle, where it stopped the engine rather than one world.
                // A config typo must not be able to do that, so both ends are clamped here.
                s.minSimDistance          = clampDistance(sec.getInt("simulation-distance.min-simulation-distance", 4));
                s.maxSimDistance          = Math.max(clampDistance(sec.getInt("simulation-distance.max-simulation-distance", 12)), s.minSimDistance);
                s.excludeView             = sec.getBoolean("view-distance.exclude", false);
                s.minViewDistance         = clampDistance(sec.getInt("view-distance.min-view-distance", 6));
                s.maxViewDistance         = Math.max(clampDistance(sec.getInt("view-distance.max-view-distance", 16)), s.minViewDistance);
                s.chunkWeight             = Math.max(sec.getDouble("chunk-weight", 1.0), 0.0);
                s.neverReduceBelowPlayers = sec.getBoolean("never-reduce-below-players", false);
                s.priorityWorld           = sec.getBoolean("priority-world", false);
                // Optional per-world check interval override. -1 (absent/<=0) means
                // "inherit the global ticks-per-check" - see DistanceEngine's tick dispatcher.
                int rawTicksPerCheck = sec.getInt("ticks-per-check", -1);
                s.ticksPerCheck = rawTicksPerCheck <= 0 ? -1 : Math.max(rawTicksPerCheck, 20);
                worldSettingsMap.put(key, s);
            }
        }

        if (!worldSettingsMap.containsKey("default")) {
            worldSettingsMap.put("default", new WorldSettings());
        }

        checkVersion(cfg, logger);
        validate(logger);
        // After validate(), so the snapshot holds the clamped values a profile should
        // fall back to - not whatever unchecked number happened to be in the file.
        snapshotProfileBase();
    }

    // Catches config mistakes that aren't simply clamped to a safe value elsewhere,
    // so admins get a clear warning instead of silently-wrong behavior.
    /**
     * The config version this build ships. Bumped whenever a release adds keys an older
     * file will not have.
     */
    public static final int CURRENT_CONFIG_VERSION = 2;

    /**
     * Warns when config.yml predates this build.
     *
     * FIX: "version: 1" sat at the top of config.yml from the very first release and was
     * never read by anything. Bukkit's saveDefaultConfig() only writes the file when it is
     * missing, so upgrading left every new key absent - the features behind them silently
     * ran on their code defaults and the admin had no way to find out. Listing the missing
     * blocks by name is the whole point: "your config is old" is not actionable, "these six
     * features are configured nowhere" is.
     */
    private void checkVersion(FileConfiguration cfg, Logger logger) {
        int fileVersion = cfg.getInt("version", 1);
        if (fileVersion >= CURRENT_CONFIG_VERSION) return;

        // Only report top-level blocks a user would recognise from the documentation.
        String[] known = {
            "update-notify", "auto-update", "idle-pregeneration", "predictive-preloading",
            "afk-player-throttling", "chunk-generation-safeguard", "density-based-scaling",
            "emergency-relief", "memory-safeguard", "profiles", "startup-grace",
            "per-player-fixed-view-distance", "per-player-fixed-simulation-distance",
        };
        List<String> missing = new java.util.ArrayList<>();
        for (String key : known) {
            if (!cfg.contains(key)) missing.add(key);
        }

        logger.warning("config.yml is version " + fileVersion + ", this build ships version "
                + CURRENT_CONFIG_VERSION + ".");
        if (missing.isEmpty()) {
            logger.warning("All known settings are present - only the version number is behind.");
        } else {
            logger.warning("These settings are missing and are running on built-in defaults: "
                    + String.join(", ", missing));
            logger.warning("Rename config.yml and restart to generate a complete one, or copy the "
                    + "missing blocks from the documentation.");
        }
    }

    /**
     * Reads adjustment-mode, working around YAML reading {@code off} as a boolean.
     *
     * YAML 1.1 - which SnakeYAML implements - resolves a bare {@code off} to the boolean
     * false. So an admin who followed the documentation and wrote {@code adjustment-mode: off}
     * never got that mode: it arrived as a Boolean, {@code getString} turned it into "false",
     * validation rejected it and fell back to "mixed" while warning about a value nobody had
     * typed. The whole documented mode was unreachable unless it happened to be quoted.
     *
     * "off" is the only mode word that collides with a YAML keyword, and a boolean is the only
     * shape it can arrive in, so mapping it back is unambiguous. {@code true} maps to "on",
     * which is not a mode and is rejected by validate() with a message naming what was read.
     */
    private static String readAdjustmentMode(org.bukkit.configuration.ConfigurationSection cfg) {
        Object raw = cfg.get("adjustment-mode");
        if (raw instanceof Boolean flag) return flag ? "on" : "off";
        return raw == null ? "mixed" : String.valueOf(raw).toLowerCase(Locale.ROOT);
    }

    private void validate(Logger logger) {
        if (!adjustmentMode.equals("proactive") && !adjustmentMode.equals("reactive")
                && !adjustmentMode.equals("mixed") && !adjustmentMode.equals("off")) {
            logger.warning("Unknown adjustment-mode '" + adjustmentMode + "' - falling back to 'mixed'. Valid values: proactive, reactive, mixed, off.");
            adjustmentMode = "mixed";
        }
        if (!emptyWorldTarget.equals("min") && !emptyWorldTarget.equals("max") && !emptyWorldTarget.equals("keep")) {
            logger.warning("Unknown proactive-mode-settings.empty-world-target '" + emptyWorldTarget
                    + "' - falling back to 'min'. Valid values: min, max, keep.");
            emptyWorldTarget = "min";
        }
        if (perPlayerFixedViewEnabled && perPlayerFixedSimEnabled
                && perPlayerFixedViewPermPrefix.equals(perPlayerFixedSimPermPrefix)) {
            logger.warning("per-player-fixed-view-distance and per-player-fixed-simulation-distance use the same "
                    + "permission-prefix ('" + perPlayerFixedViewPermPrefix + "') - every permission would set BOTH "
                    + "values. Give them different prefixes.");
        }
        if (complexityWeightingEnabled && complexityWeights.isEmpty()) {
            logger.warning("use-complexity-weighting is on but complexity-weights is empty - every chunk "
                    + "then weighs the same and the feature has no effect. Remove the empty "
                    + "complexity-weights block to use the built-in weights.");
        }
        if (increaseMsptThreshold >= decreaseMsptThreshold) {
            logger.warning(String.format(
                    "increase-mspt-threshold (%.1f) should be lower than decrease-mspt-threshold (%.1f) - "
                            + "otherwise increase/decrease conditions can conflict or leave a dead zone.",
                    increaseMsptThreshold, decreaseMsptThreshold));
        }
        if (msptVarianceEnabled && msptVarianceMinSamples > msptVarianceSampleWindow) {
            logger.warning("mspt-variance.min-samples (" + msptVarianceMinSamples + ") is greater than sample-window ("
                    + msptVarianceSampleWindow + ") - variance will never have enough samples to trigger.");
        }
        for (Map.Entry<String, WorldSettings> entry : worldSettingsMap.entrySet()) {
            WorldSettings s = entry.getValue();
            if (!s.excludeView && !s.excludeSimulation && s.maxViewDistance < s.minSimDistance) {
                logger.warning("world-settings." + entry.getKey() + ": max-view-distance (" + s.maxViewDistance
                        + ") is lower than min-simulation-distance (" + s.minSimDistance
                        + ") - view distance will be forced down to match simulation distance, wasting the configured simulation-distance capacity.");
            }
        }
    }

    /**
     * Holds a configured distance inside the [2, 32] range Minecraft accepts.
     *
     * This existed and was applied to the AFK values, the chunk-generation emergency
     * distance and the profile caps - but not to the per-world minima and maxima or to
     * startup grace, which are the values that end up in World#setViewDistance. A
     * max-view-distance of 53 therefore reached the setter and threw from inside the check
     * cycle, stopping the engine. Those call sites use it now too.
     */
    private static int clampDistance(int value) {
        return Math.min(Math.max(value, 2), 32);
    }

    // The config.yml values of everything a profile may overwrite, captured at the end of
    // load(). Profiles are an overlay, so they need something to be an overlay ON.
    private double baseDecreaseMspt, baseIncreaseMspt;
    private int    baseMaxIncreaseStep, baseMaxDecreaseStep;
    private int    basePassedIncrease, basePassedDecrease;
    private int    baseTickingTarget, baseNonTickingTarget;

    /** Called at the end of load(), once the file's own values are in place. */
    private void snapshotProfileBase() {
        baseDecreaseMspt     = decreaseMsptThreshold;
        baseIncreaseMspt     = increaseMsptThreshold;
        baseMaxIncreaseStep  = maxIncreaseStep;
        baseMaxDecreaseStep  = maxDecreaseStep;
        basePassedIncrease   = passedChecksForIncrease;
        basePassedDecrease   = passedChecksForDecrease;
        baseTickingTarget    = globalTickingChunkTarget;
        baseNonTickingTarget = globalNonTickingChunkTarget;
    }

    /** Undoes any profile overlay, back to what config.yml actually says. */
    private void restoreProfileBase() {
        decreaseMsptThreshold       = baseDecreaseMspt;
        increaseMsptThreshold       = baseIncreaseMspt;
        maxIncreaseStep             = baseMaxIncreaseStep;
        maxDecreaseStep             = baseMaxDecreaseStep;
        passedChecksForIncrease     = basePassedIncrease;
        passedChecksForDecrease     = basePassedDecrease;
        globalTickingChunkTarget    = baseTickingTarget;
        globalNonTickingChunkTarget = baseNonTickingTarget;
    }

    /**
     * Overlays a named profile's values on top of the already-loaded config.
     *
     * Deliberately a post-load overlay rather than a second config source: everything
     * is validated and clamped normally first, and the profile then moves individual
     * knobs. Switching back is just a reload.
     *
     * @return false if no such profile exists (the config is then left untouched)
     */
    public boolean applyProfile(String name, Logger logger) {
        String key = name == null ? "" : name.trim().toLowerCase(Locale.ROOT);
        boolean toNormal = key.equals("normal") || key.isEmpty();

        // FIX: the overlay was torn down before the name was looked up, so a mistyped
        // /vdt profile reverted whatever profile was running and THEN reported "unknown
        // profile" - the command said it had done nothing while it had just dropped every
        // value the active profile set, and activeProfile went on naming that profile, so
        // /vdt status kept reporting it as in effect for the rest of the session. Nothing
        // is touched until the name is known to be one we can apply.
        Map<String, Object> values = toNormal ? null : profiles.get(key);
        if (!toNormal && values == null) return false;

        profileMaxViewCap = -1;
        profileMaxSimCap  = -1;

        // FIX: a profile overwrote these fields in place and nothing ever put them back.
        // Switching event-mode -> night-mode kept event-mode's thresholds for every key the
        // second profile did not happen to mention, and "normal" reset nothing but the two
        // caps - so a server stayed on its event settings indefinitely after the event, with
        // no way to tell. Only /vdt reload recovered, because that re-reads the file. Every
        // profile-writable field is restored from the values load() saw before the overlay
        // is applied, which makes profile switching stateless and "normal" mean what both
        // the config and the command claim it means.
        restoreProfileBase();

        if (toNormal) {
            activeProfile = "normal";
            return true;
        }

        for (Map.Entry<String, Object> e : values.entrySet()) {
            Object v = e.getValue();
            switch (e.getKey()) {
                case "decrease-mspt-threshold" -> decreaseMsptThreshold = toDouble(v, decreaseMsptThreshold);
                case "increase-mspt-threshold" -> increaseMsptThreshold = toDouble(v, increaseMsptThreshold);
                case "max-increase-step"       -> maxIncreaseStep = Math.max((int) toDouble(v, maxIncreaseStep), 1);
                case "max-decrease-step"       -> maxDecreaseStep = Math.max((int) toDouble(v, maxDecreaseStep), 1);
                case "passed-checks-for-increase" -> passedChecksForIncrease = Math.max((int) toDouble(v, passedChecksForIncrease), 1);
                case "passed-checks-for-decrease" -> passedChecksForDecrease = Math.max((int) toDouble(v, passedChecksForDecrease), 1);
                case "max-view-distance-cap"   -> profileMaxViewCap = clampDistance((int) toDouble(v, 32));
                case "max-simulation-distance-cap" -> profileMaxSimCap = clampDistance((int) toDouble(v, 32));
                case "global-ticking-chunk-count-target"     -> globalTickingChunkTarget = (int) toDouble(v, globalTickingChunkTarget);
                case "global-non-ticking-chunk-count-target" -> globalNonTickingChunkTarget = (int) toDouble(v, globalNonTickingChunkTarget);
                default -> logger.warning("profiles." + key + ": unknown key '" + e.getKey() + "' - ignored.");
            }
        }
        activeProfile = key;
        return true;
    }

    private static double toDouble(Object o, double fallback) {
        return o instanceof Number n ? n.doubleValue() : fallback;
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
