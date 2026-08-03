package de.empireblocks.viewDistanceTweaks.config;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Bundles of config.yml overrides applied by /vdt preset. Values are dotted
 * config paths (as accepted by {@code FileConfiguration#set}) mapped to the
 * value to set — a starting point to tune further, not a final answer for
 * every server.
 */
public final class ConfigPresets {

    private ConfigPresets() {}

    public static final Map<String, Map<String, Object>> PRESETS = new LinkedHashMap<>();

    static {
        // Few players, plenty of headroom: prioritize view/sim quality, only react
        // to genuine overload instead of proactively starving distances.
        Map<String, Object> small = new LinkedHashMap<>();
        small.put("adjustment-mode", "mixed");
        small.put("reactive-mode-settings.increase-mspt-threshold", 35.0);
        small.put("reactive-mode-settings.decrease-mspt-threshold", 45.0);
        small.put("proactive-mode-settings.global-ticking-chunk-count-target", 8000);
        small.put("proactive-mode-settings.global-non-ticking-chunk-count-target", 9000);
        small.put("world-settings.default.simulation-distance.max-simulation-distance", 12);
        small.put("world-settings.default.view-distance.max-view-distance", 20);
        small.put("world-settings.default.never-reduce-below-players", true);
        PRESETS.put("small-server", small);

        // Many players across possibly several worlds: protect TPS aggressively,
        // tighter budget targets and a lower ceiling per world.
        Map<String, Object> large = new LinkedHashMap<>();
        large.put("adjustment-mode", "mixed");
        large.put("reactive-mode-settings.increase-mspt-threshold", 38.0);
        large.put("reactive-mode-settings.decrease-mspt-threshold", 44.0);
        large.put("reactive-mode-settings.max-decrease-step", 2);
        large.put("reactive-mode-settings.prioritize-simulation-distance", true);
        large.put("proactive-mode-settings.global-ticking-chunk-count-target", 4000);
        large.put("proactive-mode-settings.global-non-ticking-chunk-count-target", 5000);
        large.put("world-settings.default.simulation-distance.max-simulation-distance", 8);
        large.put("world-settings.default.view-distance.max-view-distance", 12);
        PRESETS.put("large-network", large);

        // TPS above all else: small ceilings, reactive-only, tight thresholds, quick
        // to shrink. Expect visibly shorter view distances in exchange for stability.
        Map<String, Object> performance = new LinkedHashMap<>();
        performance.put("adjustment-mode", "reactive");
        performance.put("reactive-mode-settings.increase-mspt-threshold", 35.0);
        performance.put("reactive-mode-settings.decrease-mspt-threshold", 42.0);
        performance.put("reactive-mode-settings.max-decrease-step", 3);
        performance.put("reactive-mode-settings.prioritize-simulation-distance", true);
        performance.put("reactive-mode-settings.mspt-tracker-settings.mspt-variance.variance-threshold", 6.0);
        performance.put("world-settings.default.simulation-distance.max-simulation-distance", 6);
        performance.put("world-settings.default.view-distance.max-view-distance", 8);
        PRESETS.put("performance-first", performance);
    }
}
