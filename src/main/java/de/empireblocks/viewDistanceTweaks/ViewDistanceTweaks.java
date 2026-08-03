package de.empireblocks.viewDistanceTweaks;

import de.empireblocks.viewDistanceTweaks.command.VdtCommand;
import de.empireblocks.viewDistanceTweaks.config.VdtConfig;
import de.empireblocks.viewDistanceTweaks.engine.DistanceEngine;
import de.empireblocks.viewDistanceTweaks.engine.FixedViewListener;
import de.empireblocks.viewDistanceTweaks.engine.MsptTracker;
import de.empireblocks.viewDistanceTweaks.integration.UpdateChecker;
import de.empireblocks.viewDistanceTweaks.integration.VdtPlaceholderExpansion;
import de.empireblocks.viewDistanceTweaks.metrics.BStatsSetup;
import org.bukkit.Bukkit;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.util.Objects;

/**
 * ViewDistanceTweaks – de.empireblocks
 * Dynamic view & simulation distance adjustment per world, automatic and MSPT-aware.
 *
 * This class only handles plugin lifecycle (enable/disable) and wires together the
 * building blocks that hold the actual logic:
 *   - {@link VdtConfig}              config.yml, parsed once and shared by reference
 *   - {@link MsptTracker}            reads MSPT/TPS/tick-variance from Paper's API
 *   - {@link DistanceEngine}         decides and applies sim/view distance changes,
 *                                    dispatched per-world every tick (see {@link DistanceEngine#tick()})
 *   - {@link VdtCommand}             /vdt command + tab completion
 *   - {@link UpdateChecker}          Modrinth update check
 *   - {@link VdtPlaceholderExpansion} PlaceholderAPI integration
 *   - {@link BStatsSetup}            bStats metrics
 *
 * Compatible with Paper 1.21.x / 26.x
 */
public final class ViewDistanceTweaks extends JavaPlugin {

    // bStats plugin ID (https://bstats.org/plugin/bukkit/ViewDistanceTweaks/32343)
    private static final int BSTATS_ID = 32343;

    // Modrinth project ID for update checking
    public static final String MODRINTH_PROJECT_ID = "X7x1kZUF";

    private final VdtConfig config = new VdtConfig();

    private MsptTracker    msptTracker;
    private DistanceEngine engine;
    private UpdateChecker  updateChecker;

    private BukkitTask tickTask;

    @Override
    public void onEnable() {
        saveDefaultConfig();

        msptTracker   = new MsptTracker(config);
        engine        = new DistanceEngine(this, config, msptTracker);
        updateChecker = new UpdateChecker(this, MODRINTH_PROJECT_ID);

        reloadConfiguration();

        // Single per-tick driver: advances the engine's clock, samples MSPT for the
        // collection-period window, expires temporary overrides, and dispatches each
        // world's own check according to its effective interval (global default or
        // its own world-settings override). See DistanceEngine#tick().
        tickTask = Bukkit.getScheduler().runTaskTimer(this, engine::tick, 0L, 1L);

        if (config.pluginEnabled && config.startupGraceEnabled) {
            engine.applyStartupGrace();
        }

        if (config.pluginEnabled) {
            engine.armSchedule();
        }

        // Register commands
        VdtCommand commandHandler = new VdtCommand(this, config, msptTracker, engine, updateChecker);
        Objects.requireNonNull(getCommand("vdt")).setExecutor(commandHandler);
        Objects.requireNonNull(getCommand("vdt")).setTabCompleter(commandHandler);

        // FIX: keep per-player-fixed-view-distance correct immediately on join/world-change
        // instead of waiting for the next scheduled global check cycle — see FixedViewListener.
        Bukkit.getPluginManager().registerEvents(new FixedViewListener(this, engine), this);

        // PlaceholderAPI
        if (Bukkit.getPluginManager().getPlugin("PlaceholderAPI") != null) {
            new VdtPlaceholderExpansion(this, config, msptTracker, engine).register();
            getLogger().info("PlaceholderAPI integration enabled.");
        } else {
            getLogger().info("PlaceholderAPI not found – placeholders disabled.");
        }

        // bStats
        BStatsSetup.setup(this, BSTATS_ID, config, msptTracker, engine);

        // Update checker (async, doesn't block server startup)
        if (config.updateCheckerEnabled) {
            Bukkit.getScheduler().runTaskAsynchronously(this, updateChecker::checkForUpdates);
        }

        getLogger().info("ViewDistanceTweaks started. Mode: " + config.adjustmentMode
                + " | Plugin active: " + config.pluginEnabled);
    }

    @Override
    public void onDisable() {
        if (tickTask != null) tickTask.cancel();
        getLogger().info("ViewDistanceTweaks disabled.");
    }

    /** Re-reads config.yml into the shared {@link VdtConfig} instance. */
    public void reloadConfiguration() {
        reloadConfig();
        config.load(getConfig(), getLogger());
    }
}
