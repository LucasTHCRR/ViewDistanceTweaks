package dev.paperstream.viewdistancetweaks;

import dev.paperstream.viewdistancetweaks.command.VdtCommand;
import dev.paperstream.viewdistancetweaks.config.ConfigUpgrader;
import dev.paperstream.viewdistancetweaks.config.Messages;
import dev.paperstream.viewdistancetweaks.config.VdtConfig;
import dev.paperstream.viewdistancetweaks.engine.DistanceEngine;
import dev.paperstream.viewdistancetweaks.engine.FixedViewListener;
import dev.paperstream.viewdistancetweaks.engine.MsptTracker;
import dev.paperstream.viewdistancetweaks.engine.PerWorldMsptTracker;
import dev.paperstream.viewdistancetweaks.integration.AutoUpdater;
import dev.paperstream.viewdistancetweaks.integration.UpdateChecker;
import dev.paperstream.viewdistancetweaks.integration.VdtPlaceholderExpansion;
import dev.paperstream.viewdistancetweaks.metrics.BStatsSetup;
import dev.paperstream.viewdistancetweaks.report.ReportService;
import dev.paperstream.viewdistancetweaks.util.SchedulerAdapter;
import org.bukkit.Bukkit;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.Objects;

// Just plugin lifecycle here, the actual logic lives in VdtConfig/MsptTracker/DistanceEngine etc.
public final class ViewDistanceTweaks extends JavaPlugin {

    // bStats plugin ID (https://bstats.org/plugin/bukkit/ViewDistance-Tweaks/32343).
    // The hyphen is part of the registered name; without it bStats only redirects.
    private static final int BSTATS_ID = 32343;

    // Modrinth project ID for update checking
    public static final String MODRINTH_PROJECT_ID = "X7x1kZUF";

    /** How often to re-check Modrinth after the one at startup: six hours. */
    private static final long UPDATE_RECHECK_TICKS = 6L * 60L * 60L * 20L;

    private final VdtConfig config   = new VdtConfig();
    private final Messages  messages = new Messages();

    private MsptTracker      msptTracker;
    private PerWorldMsptTracker perWorldMspt;
    private DistanceEngine   engine;
    private UpdateChecker    updateChecker;
    private AutoUpdater      autoUpdater;
    private SchedulerAdapter scheduler;
    private ReportService    reports;

    @Override
    public void onEnable() {
        saveDefaultConfig();

        // folia-support - Folia removed the classic Bukkit scheduler's task
        // methods, so runTaskTimer() below used to throw UnsupportedOperationException and
        // the plugin never started there at all. SchedulerAdapter picks the right scheduler
        // and is a no-op wrapper on plain Paper.
        scheduler     = new SchedulerAdapter(this);
        msptTracker   = new MsptTracker(config);
        perWorldMspt  = new PerWorldMsptTracker(this, config);
        engine        = new DistanceEngine(this, config, msptTracker, scheduler, perWorldMspt);
        updateChecker = new UpdateChecker(this, config, MODRINTH_PROJECT_ID, scheduler);
        autoUpdater   = new AutoUpdater(this, updateChecker);
        reports       = new ReportService(this, config, scheduler, engine.diagnostics());

        reloadConfiguration();

        // Single per-tick driver: advances the engine's clock, samples MSPT for the
        // collection-period window, expires temporary overrides, and dispatches each
        // world's own check according to its effective interval (global default or
        // its own world-settings override). See DistanceEngine#tick().
        scheduler.runRepeating(engine::tick, 1L, 1L);
        if (config.diagnosticsEnabled || config.reportDailyEnabled) engine.diagnostics().start(scheduler.platformName());
        // alle 30 Sekunden pruefen, ob der taegliche Bericht dran ist
        scheduler.runRepeating(reports::tickDaily, 600L, 600L);

        if (config.pluginEnabled && config.startupGraceEnabled) {
            engine.applyStartupGrace();
        }

        if (config.pluginEnabled) {
            engine.armSchedule();
        }

        // Register commands
        VdtCommand commandHandler = new VdtCommand(this, config, messages, msptTracker, engine, updateChecker, autoUpdater);
        Objects.requireNonNull(getCommand("vdt")).setExecutor(commandHandler);
        Objects.requireNonNull(getCommand("vdt")).setTabCompleter(commandHandler);

        // Keep per-player-fixed-view-distance correct immediately on join/world-change
        // instead of waiting for the next scheduled global check cycle - see FixedViewListener.
        Bukkit.getPluginManager().registerEvents(new FixedViewListener(scheduler, engine), this);
        // Chunk-generation-safeguard - needs its own listener to see chunks
        // actually being generated rather than merely loaded off disk.
        Bukkit.getPluginManager().registerEvents(engine.chunkGenTracker(), this);

        // Resolved after every plugin is up, so an EssentialsX AFK hook can be found.
        engine.afkTracker().hookEssentials();

        // Idle-pregeneration - pick up a run that a crash or a scheduled reboot
        // interrupted. Without this the progress file would sit on disk unread and the run
        // would silently restart from the beginning the next time the server emptied.
        // Not gated on the config flag: a progress file only exists because a run was
        // genuinely in progress, and a manually started one deserves to survive a restart.
        if (engine.preGenerator().loadState()) {
            getLogger().info("Resumed interrupted pre-generation for "
                    + engine.preGenerator().world() + " at "
                    + engine.preGenerator().processedCount() + "/"
                    + engine.preGenerator().totalChunks() + " chunks.");
        }

        // PlaceholderAPI
        if (Bukkit.getPluginManager().getPlugin("PlaceholderAPI") != null) {
            new VdtPlaceholderExpansion(this, config, msptTracker, engine).register();
            getLogger().info("PlaceholderAPI integration enabled.");
        } else {
            getLogger().info("PlaceholderAPI not found - placeholders disabled.");
        }

        // bStats
        BStatsSetup.setup(this, BSTATS_ID, config, msptTracker, engine);

        // Update checker (async, doesn't block server startup)
        if (config.updateCheckerEnabled) {
            runUpdateCheck();
            // The check used to run exactly once, here.
            scheduler.runRepeating(this::runUpdateCheck, UPDATE_RECHECK_TICKS, UPDATE_RECHECK_TICKS);
        }

        getLogger().info("ViewDistanceTweaks started. Mode: " + config.adjustmentMode
                + " | Plugin active: " + config.pluginEnabled
                + " | Platform: " + scheduler.platformName());
    }

    @Override
    public void onDisable() {
        if (scheduler != null) scheduler.cancelAll();
        if (engine != null) engine.diagnostics().stop();
        // Never leave a world with its weather cleared and clock frozen because the
        // plugin happened to be unloaded while emergency relief was engaged.
        if (engine != null) {
            // A reload is the point at which someone has had a chance to act on the
            // "something else writes this world" warning, so give every world another go.
            engine.clearContested();
            engine.emergencyRelief().restoreAll();
            // Flush pre-generation progress, so a planned restart costs nothing.
            engine.preGenerator().shutdown();
        }
        // Hands hosting over to another consumer if this plugin was the one measuring.
        if (perWorldMspt != null) perWorldMspt.shutdown();
        getLogger().info("ViewDistanceTweaks disabled.");
    }

    /**
     * One update check, off the main thread, plus the download it may justify.
     *
     * The re-check reads config.updateCheckerEnabled again rather than relying on the flag
     * that scheduled it, so switching update-notify off and reloading stops the timer's
     * effect immediately instead of at the next restart.
     */
    private void runUpdateCheck() {
        if (!config.updateCheckerEnabled) return;
        scheduler.runAsync(() -> {
            updateChecker.checkForUpdates();
            // Auto-update - runs inside the same async task so the download
            // only starts once the check that justifies it has actually finished, and
            // so neither ever touches the main thread. The new jar goes to Bukkit's
            // update folder and is installed on the next start; see AutoUpdater.
            if (config.autoUpdateEnabled && updateChecker.isNewerAvailable()) {
                autoUpdater.logResult(autoUpdater.run(getFile()));
            }
        });
    }

    /** The scheduler abstraction - Bukkit's main-thread scheduler, or Folia's regionized ones. */
    public ReportService reports() {
        return reports;
    }

    public SchedulerAdapter scheduler() {
        return scheduler;
    }

    /**
     * This plugin's own jar. JavaPlugin#getFile() is protected, so the auto-updater -
     * which needs the exact file name to stage a replacement under - gets it through here.
     */
    public java.io.File pluginJar() {
        return getFile();
    }


    /** Tops up config.yml with whatever a newer build added, before it is read. */
    private void upgradeConfigFile() {
        String shipped;
        try (java.io.InputStream in = getResource("config.yml")) {
            if (in == null) return;
            shipped = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        } catch (java.io.IOException e) {
            getLogger().warning("Could not read the bundled config.yml: " + e.getMessage());
            return;
        }

        ConfigUpgrader.Result result = ConfigUpgrader.upgrade(
                new java.io.File(getDataFolder(), "config.yml").toPath(),
                shipped, VdtConfig.CURRENT_CONFIG_VERSION);

        if (result.failure() != null) {
            getLogger().warning("config.yml could not be updated automatically ("
                    + result.failure() + "). Your file is unchanged.");
            return;
        }
        if (!result.retuned().isEmpty()) {
            getLogger().info("Moved " + result.retuned().size() + " setting(s) from the old default to the new one: "
                    + String.join(", ", result.retuned())
                    + ". Values you had changed yourself were left alone. Previous file: config.yml.bak.");
        }
        if (!result.added().isEmpty()) {
            getLogger().info("Added " + result.added().size() + " missing block(s) to config.yml: "
                    + String.join(", ", result.added())
                    + ". Your previous file is kept as config.yml.bak.");
        } else if (result.versionBumped() && result.retuned().isEmpty()) {
            getLogger().info("config.yml was already complete; its version marker is now up to date.");
        }
    }

    // Re-reads config.yml and messages.yml into the shared instances
    public void reloadConfiguration() {
        upgradeConfigFile();
        reloadConfig();
        config.load(getConfig(), getLogger());
        // A reload re-reads the base config, which wipes any profile overlay - re-apply
        // the profile that was active so /vdt reload doesn't silently drop it.
        String wanted = config.activeProfile;
        if (wanted != null && !wanted.equals("normal") && !config.applyProfile(wanted, getLogger())) {
            getLogger().warning("Active profile '" + wanted + "' no longer exists in config.yml - back to normal.");
            config.applyProfile("normal", getLogger());
        }
        messages.load(this);
        // per-world-mspt - restarted rather than left alone, so toggling the
        // feature or changing its sample interval takes effect on /vdt reload instead of
        // needing a restart. start() shuts down any previous instance first.
        if (perWorldMspt != null) perWorldMspt.start();
        if (engine != null) {
            engine.emergencyRelief().restoreAll();
            // The Essentials hook was resolved once at startup and never again, so
            // switching afk-use-essentials on and reloading left the plugin quietly using
            // Paper's idle timer until the next restart, with no line to say so. Resolving
            // it here also picks up an EssentialsX that was installed since.
            engine.afkTracker().hookEssentials();
            if ((config.diagnosticsEnabled || config.reportDailyEnabled) && !engine.diagnostics().isActive()) {
                engine.diagnostics().start(scheduler.platformName());
            } else {
                engine.diagnostics().configReloaded();
            }
            if (config.reportDailyEnabled) {
                var at = ReportService.parseDailyTime(config.reportDailyTime);
                if (at == null) {
                    getLogger().warning("report-upload.daily.time \"" + config.reportDailyTime + "\" is not HH:mm, no daily report will be sent.");
                } else {
                    getLogger().info("Daily report is ON: anonymised diagnostics go to " + config.reportUrl + " at " + at
                            + " server time. What is sent and what is not: " + reports.privacyUrl()
                            + " Switch it off with report-upload.daily.enabled: false.");
                }
            }
        }
    }
}
