package dev.paperstream.viewdistancetweaks.command;

import dev.paperstream.viewdistancetweaks.ViewDistanceTweaks;
import dev.paperstream.viewdistancetweaks.config.ConfigPresets;
import dev.paperstream.viewdistancetweaks.config.Messages;
import dev.paperstream.viewdistancetweaks.config.VdtConfig;
import dev.paperstream.viewdistancetweaks.config.WorldSettings;
import dev.paperstream.viewdistancetweaks.engine.ConfigAnalyzer;
import dev.paperstream.viewdistancetweaks.engine.DistanceEngine;
import dev.paperstream.viewdistancetweaks.engine.MsptTracker;
import dev.paperstream.viewdistancetweaks.engine.PerWorldMsptTracker;
import dev.paperstream.viewdistancetweaks.engine.PlanEntry;
import dev.paperstream.viewdistancetweaks.engine.PreGenerator;
import dev.paperstream.viewdistancetweaks.integration.AutoUpdater;
import dev.paperstream.viewdistancetweaks.integration.UpdateChecker;
import dev.paperstream.viewdistancetweaks.util.DistanceWriterScanner;
import dev.paperstream.viewdistancetweaks.util.MemoryMonitor;
import de.empireblocks.worldmspttracker.api.WorldMsptSample;
import static dev.paperstream.viewdistancetweaks.util.TextUtil.parseInt;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/** Handles /vdt and its subcommands, plus tab-completion. */
public final class VdtCommand implements CommandExecutor, TabCompleter {

    private final ViewDistanceTweaks plugin;
    private final VdtConfig          config;
    private final Messages           messages;
    private final MsptTracker        msptTracker;
    private final DistanceEngine     engine;
    private final UpdateChecker      updateChecker;
    private final AutoUpdater        autoUpdater;

    public VdtCommand(ViewDistanceTweaks plugin, VdtConfig config, Messages messages,
                      MsptTracker msptTracker, DistanceEngine engine,
                      UpdateChecker updateChecker, AutoUpdater autoUpdater) {
        this.plugin = plugin;
        this.config = config;
        this.messages = messages;
        this.msptTracker = msptTracker;
        this.engine = engine;
        this.updateChecker = updateChecker;
        this.autoUpdater = autoUpdater;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!requirePermission(sender, "viewdistancetweaks.command.vdt")) return true;
        if (args.length == 0) { sendHelp(sender); return true; }

        switch (args[0].toLowerCase()) {
            case "reload" -> {
                if (!requirePermission(sender, "viewdistancetweaks.vdt.command.reload")) return true;
                plugin.reloadConfiguration();
                engine.clearAllTemporaryOverrides();
                if (config.pluginEnabled) engine.armSchedule();
                // Apply the reloaded per-player settings straight away - enabling/disabling
                // the features or changing a permission-prefix used to only take effect on the
                // next sweep, which made reload look like it did nothing.
                engine.applyPerPlayerOverrides();
                sender.sendMessage(messages.get("reloaded"));
            }
            case "status" -> {
                if (!requirePermission(sender, "viewdistancetweaks.vdt.command.status")) return true;
                if (hasFlag(args, "--fixed")) { sendFixedStatus(sender); return true; }
                sendStatus(sender, hasFlag(args, "--weight"));
            }
            case "profile" -> {
                // This used to require the preset permission. The two are not the same
                // level of trust - /vdt preset rewrites config.yml on disk, /vdt profile only
                // lays a temporary overlay that "normal" undoes - so handing someone the
                // in-event switch also handed them the config file. Own node now.
                if (!requirePermission(sender, "viewdistancetweaks.vdt.command.profile")) return true;
                sendProfile(sender, args);
            }
            case "history" -> {
                if (!requirePermission(sender, "viewdistancetweaks.vdt.command.status")) return true;
                sendHistory(sender);
            }
            case "diagnose" -> {
                if (!requirePermission(sender, "viewdistancetweaks.vdt.command.reload")) return true;
                var diag = engine.diagnostics();
                String sub = args.length > 1 ? args[1].toLowerCase() : "status";
                if (sub.equals("note")) {
                    if (args.length < 3) { sender.sendMessage(messages.get("diagnose.note-usage")); return true; }
                    String text = String.join(" ", java.util.Arrays.copyOfRange(args, 2, args.length));
                    sender.sendMessage(messages.get(diag.note(text) ? "diagnose.note-saved" : "diagnose.inactive",
                            "folder", diag.folder().getPath()));
                    return true;
                }
                if (sub.equals("send") || sub.equals("delete") || sub.equals("reports")) {
                    handleReports(sender, sub, args);
                    return true;
                }
                if (sub.equals("on")) diag.start(plugin.scheduler().platformName());
                else if (sub.equals("off")) diag.stop();
                sender.sendMessage(messages.get(diag.isActive() ? "diagnose.active" : "diagnose.inactive",
                        "folder", diag.folder().getPath()));
                if (diag.isActive()) {
                    sender.sendMessage(messages.get("diagnose.status",
                            "file", diag.todayFile().getName(),
                            "size", String.format("%.1f", diag.todayFile().length() / 1024.0),
                            "entries", diag.entriesToday(),
                            "interval", config.diagnosticsIntervalSeconds));
                }
            }
            case "doctor" -> {
                if (!requirePermission(sender, "viewdistancetweaks.vdt.command.status")) return true;
                sendDoctor(sender);
            }
            case "analyze", "analyse" -> {
                if (!requirePermission(sender, "viewdistancetweaks.vdt.command.status")) return true;
                sendAnalysis(sender);
            }
            case "simulate" -> {
                if (!requirePermission(sender, "viewdistancetweaks.vdt.command.simulate")) return true;
                if (!config.pluginEnabled) {
                    sender.sendMessage(messages.get("simulate.disabled"));
                    return true;
                }
                String worldFilter = args.length > 1 ? args[1] : null;
                if (worldFilter != null && Bukkit.getWorld(worldFilter) == null) {
                    sender.sendMessage(messages.get("world-not-found", "world", worldFilter));
                    return true;
                }
                sendSimulation(sender, worldFilter);
            }
            case "simulationdistance" -> {
                if (!requirePermission(sender, "viewdistancetweaks.vdt.command.simulationdistance")) return true;
                if (args.length < 2) { sender.sendMessage(messages.get("override.usage-sim")); return true; }
                int dist = parseInt(args[1], -1);
                if (!validDistance(sender, args[1], dist)) return true;
                String worldName = args.length > 2 && !args[2].startsWith("--") ? args[2] : null;
                applyOverride(sender, worldName, dist, -1, parseDuration(args), messages.getRaw("override.label-sim"));
            }
            case "viewdistance" -> {
                if (!requirePermission(sender, "viewdistancetweaks.vdt.command.viewdistance")) return true;
                if (args.length < 2) { sender.sendMessage(messages.get("override.usage-view")); return true; }
                int dist = parseInt(args[1], -1);
                if (!validDistance(sender, args[1], dist)) return true;
                String worldName = args.length > 2 && !args[2].startsWith("--") ? args[2] : null;
                applyOverride(sender, worldName, -1, dist, parseDuration(args), messages.getRaw("override.label-view"));
            }
            case "enable" -> {
                if (!requirePermission(sender, "viewdistancetweaks.vdt.command.reload")) return true;
                config.pluginEnabled = true;
                engine.armSchedule();
                sender.sendMessage(messages.get("enabled"));
            }
            case "disable" -> {
                if (!requirePermission(sender, "viewdistancetweaks.vdt.command.reload")) return true;
                config.pluginEnabled = false;
                sender.sendMessage(messages.get("disabled"));
            }
            // The only subcommand with no node of its own - it fell through to the
            // base /vdt permission while every other read-only view (status, history,
            // simulate) required one. Reuses the status node rather than inventing a new
            // one, so nobody's existing grants change meaning: it reads the same figures
            // /vdt status already prints.
            case "mspt" -> {
                if (!requirePermission(sender, "viewdistancetweaks.vdt.command.status")) return true;
                sendMspt(sender, args);
            }
            case "update" -> {
                if (!requirePermission(sender, "viewdistancetweaks.vdt.command.reload")) return true;
                // "download" stages the new jar right away, even with auto-update switched
                // off - otherwise the only way to test the feature would be to edit the
                // config and restart, which is exactly what it exists to avoid.
                boolean forceDownload = args.length > 1 && args[1].equalsIgnoreCase("download");
                sender.sendMessage(messages.get("update.checking"));
                plugin.scheduler().runAsync(() -> {
                    updateChecker.checkForUpdates();
                    String latestVersion = updateChecker.getLatestVersion();

                    if (latestVersion == null) {
                        plugin.scheduler().runGlobal(() -> sender.sendMessage(messages.get("update.failed")));
                        return;
                    }
                    if (!updateChecker.isNewerAvailable()) {
                        // This reported latestVersion, while the log line from
                        // UpdateChecker reports the installed one - the same {version}
                        // placeholder meaning two different things in two messages printed
                        // one after the other by this very command. On a beta build with the
                        // default accepted-release-types the newest accepted version is an
                        // OLDER release, so a server on 2.9.2-BETA was told "up to date
                        // (2.8.3-RELEASE)", which reads as though 2.8.3 were installed.
                        String current = updateChecker.currentVersion();
                        boolean ahead  = UpdateChecker.compareVersions(current, latestVersion) > 0;
                        plugin.scheduler().runGlobal(() -> sender.sendMessage(ahead
                                // Worth saying plainly: nothing in the accepted channels will
                                // ever be offered until a version there passes this one.
                                ? messages.get("update.ahead", "version", current, "latest", latestVersion)
                                : messages.get("update.up-to-date", "version", current)));
                        return;
                    }

                    plugin.scheduler().runGlobal(() -> {
                        sender.sendMessage(messages.get("update.available", "version", latestVersion));
                        sender.sendMessage(messages.get("update.link", "project", ViewDistanceTweaks.MODRINTH_PROJECT_ID));
                        if (!forceDownload && !config.autoUpdateEnabled) {
                            sender.sendMessage(messages.get("update.auto-disabled"));
                        }
                    });

                    if (!forceDownload && !config.autoUpdateEnabled) return;

                    // Still on the async thread - the download must never touch the main one.
                    plugin.scheduler().runGlobal(() ->
                            sender.sendMessage(messages.get("update.downloading", "version", latestVersion)));
                    AutoUpdater.Result result = autoUpdater.run(plugin.pluginJar());
                    autoUpdater.logResult(result);
                    plugin.scheduler().runGlobal(() -> sender.sendMessage(switch (result.status()) {
                        case STAGED         -> messages.get("update.staged", "version", result.version());
                        case ALREADY_STAGED -> messages.get("update.already-staged", "version", result.version());
                        case UP_TO_DATE     -> messages.get("update.up-to-date", "version", result.version());
                        default             -> messages.get("update.download-failed", "reason", String.valueOf(result.detail()));
                    }));
                });
            }
            case "preset" -> {
                if (!requirePermission(sender, "viewdistancetweaks.vdt.command.preset")) return true;
                if (args.length < 2) {
                    sender.sendMessage(messages.get("preset.usage", "presets", String.join("|", ConfigPresets.PRESETS.keySet())));
                    return true;
                }
                Map<String, Object> preset = ConfigPresets.PRESETS.get(args[1].toLowerCase());
                if (preset == null) {
                    sender.sendMessage(messages.get("preset.unknown",
                            "preset", args[1], "presets", String.join(", ", ConfigPresets.PRESETS.keySet())));
                    return true;
                }
                config.applyPreset(plugin.getConfig(), preset);
                plugin.saveConfig();
                plugin.reloadConfiguration();
                if (config.pluginEnabled) engine.armSchedule();
                sender.sendMessage(messages.get("preset.applied",
                        "preset", args[1].toLowerCase(), "count", preset.size()));
            }
            case "pregen" -> {
                if (!requirePermission(sender, "viewdistancetweaks.vdt.command.pregen")) return true;
                handlePregen(sender, args);
            }
            default -> sendHelp(sender);
        }
        return true;
    }

    // -------------------------------------------------------------------------
    // Subcommand renderers
    // -------------------------------------------------------------------------

    private void sendStatus(CommandSender sender, boolean showWeight) {
        sender.sendMessage(messages.get("status.header"));
        sender.sendMessage(messages.get("status.summary",
                "mode", config.adjustmentMode,
                "mspt", String.format("%.2f", msptTracker.getAverageMspt()),
                "tps", String.format("%.2f", msptTracker.getTps()),
                "active", config.pluginEnabled));

        if (config.msptVarianceEnabled) {
            if (msptTracker.hasEnoughVarianceSamples()) {
                double stddev = msptTracker.getMsptStdDev();
                boolean unstable = stddev > config.msptVarianceThreshold;
                String color = unstable ? "&c" : (stddev > config.msptVarianceThreshold * 0.6 ? "&e" : "&a");
                sender.sendMessage(messages.get("status.variance",
                        "color", color,
                        "stddev", String.format("%.2f", stddev),
                        "threshold", String.format("%.1f", config.msptVarianceThreshold),
                        "warning", unstable ? messages.getRaw("status.variance-unstable") : ""));
            } else {
                sender.sendMessage(messages.get("status.variance-no-samples"));
            }
        }

        if (engine.isStartupGraceActive()) {
            long remaining = Math.max(engine.getStartupGraceEndTick() - engine.getTickCounter(), 0) / 20;
            sender.sendMessage(messages.get("status.grace",
                    "seconds", remaining, "sim", config.startupGraceSim, "view", config.startupGraceView));
        }

        // This compared version strings with equals, which was left behind when 2.8
        // moved everything else to a numeric comparison. Since then getLatestVersion()
        // returns the newest COMPATIBLE version rather than the newest overall, so any
        // difference - including an older one - was announced as an update. A server on a
        // beta build with accepted-release-types left at "release" was told to "update" to
        // the older release it had already moved past.
        if (updateChecker.isNewerAvailable()) {
            sender.sendMessage(messages.get("status.update",
                    "version", updateChecker.getLatestVersion(), "project", ViewDistanceTweaks.MODRINTH_PROJECT_ID));
        }

        // 2.7 subsystem lines - only shown when the relevant feature is switched on, so
        // an admin who uses none of them sees exactly the same status output as before.
        if (!config.activeProfile.equals("normal")) {
            sender.sendMessage(messages.get("status.profile", "profile", config.activeProfile));
        }
        if (config.memorySafeguardEnabled) {
            double freePct = engine.getFreeMemoryPercent();
            sender.sendMessage(messages.get("status.memory",
                    "color", engine.isMemoryBlocking() ? "&c" : "&a",
                    "free", String.format("%.1f", freePct),
                    "threshold", String.format("%.1f", config.memoryMinFreePercent),
                    "used", dev.paperstream.viewdistancetweaks.util.MemoryMonitor.usedMb(),
                    "max", dev.paperstream.viewdistancetweaks.util.MemoryMonitor.maxMb(),
                    "warning", engine.isMemoryBlocking() ? messages.getRaw("status.memory-blocking") : ""));
        }
        if (config.afkThrottleEnabled) {
            sender.sendMessage(messages.get("status.afk",
                    "count", engine.playerSnapshot().countAfk(),
                    "source", engine.afkTracker().isUsingEssentials() ? "EssentialsX" : "Paper idle timer"));
        }
        if (config.pingThrottleEnabled) {
            sender.sendMessage(messages.get("status.ping",
                    "count", engine.playerSnapshot().countPingThrottled(),
                    "threshold", config.pingThresholdMs));
        }
        if (!engine.emergencyRelief().activeWorlds().isEmpty()) {
            sender.sendMessage(messages.get("status.relief",
                    "worlds", String.join(", ", engine.emergencyRelief().activeWorlds())));
        }

        for (World w : Bukkit.getWorlds()) {
            WorldSettings ws = config.getSettings(w.getName());
            int[] c = engine.countChunks(w, ws);
            StringBuilder line = new StringBuilder(messages.get("status.world",
                    "world", w.getName(),
                    "sim", w.getSimulationDistance(),
                    "view", w.getViewDistance(),
                    "ticking", c[0],
                    "nonticking", c[1]));
            if (showWeight) {
                line.append(messages.getRaw("status.world-weight", "weight", ws.chunkWeight));
                if (config.complexityWeightingEnabled) {
                    line.append(messages.getRaw("status.world-complexity",
                            "multiplier", engine.complexityWeigher().describe(w.getName())));
                }
            }
            if (config.chunkGenSafeguardEnabled && engine.chunkGenTracker().getRate(w.getName()) > 0) {
                line.append(messages.getRaw("status.world-chunkgen",
                        "color", engine.chunkGenTracker().isGenerating(w.getName()) ? "&c" : "&7",
                        "rate", engine.chunkGenTracker().getRate(w.getName())));
            }
            if (config.densityScalingEnabled) {
                int bonus = engine.clusterBonusFor(w);
                if (bonus > 0) line.append(messages.getRaw("status.world-cluster", "bonus", bonus));
            }
            // A world the engine has stopped managing has to say so here too. The warning
            // that announced it is logged once and then scrolls away; this is the line an
            // admin looks at when they wonder why one world no longer moves.
            if (config.clientViewCapEnabled) {
                int highest = engine.playerSnapshot().maxClientViewDistance(w.getName());
                if (highest > 0) line.append(messages.getRaw("status.world-client-view", "client", highest));
            }
            if (engine.isContested(w.getName())) {
                line.append(messages.getRaw("status.world-contested"));
            }
            long ticksUntil = engine.getTicksUntilNextCheck(w.getName());
            if (ticksUntil >= 0) {
                line.append(messages.getRaw("status.world-next-check", "seconds", ticksUntil / 20));
                if (ws.ticksPerCheck > 0) {
                    line.append(messages.getRaw("status.world-next-check-override",
                            "interval", ws.effectiveTicksPerCheck(config)));
                }
            }
            sender.sendMessage(line.toString());
        }
    }

    // Makes the permission-driven per-player overrides visible in-game. Without
    // this there was no way to tell whether a fixed distance was actually applied to a
    // player - which is exactly what made the pre-2.5 bug so hard to diagnose.
    private void sendFixedStatus(CommandSender sender) {
        sender.sendMessage(messages.get("status.fixed.header"));

        // afk-player-throttling was missing from this gate.
        if (!config.perPlayerFixedViewEnabled && !config.perPlayerFixedSimEnabled
                && !config.afkThrottleEnabled && !config.pingThrottleEnabled && !config.regionThrottleEnabled) {
            sender.sendMessage(messages.get("status.fixed.disabled"));
            return;
        }

        List<DistanceEngine.FixedOverrideInfo> active = engine.getActiveFixedOverrides();
        if (active.isEmpty()) {
            sender.sendMessage(messages.get("status.fixed.none"));
        } else {
            for (DistanceEngine.FixedOverrideInfo info : active) {
                sender.sendMessage(messages.get("status.fixed.entry",
                        "player", info.playerName(), "world", info.worldName()));
                if (info.fixedView() != null) {
                    sender.sendMessage(messages.get("status.fixed.view",
                            "value", info.fixedView(), "worldValue", info.worldView(),
                            "source", messages.getRaw(sourceKey(info.viewSource()))));
                }
                if (info.fixedSim() != null) {
                    sender.sendMessage(messages.get("status.fixed.sim",
                            "value", info.fixedSim(), "worldValue", info.worldSim(),
                            "source", messages.getRaw(sourceKey(info.simSource()))));
                }
            }
        }

        sender.sendMessage(messages.get("status.fixed.hint",
                "viewPrefix", config.perPlayerFixedViewPermPrefix,
                "simPrefix", config.perPlayerFixedSimPermPrefix));
    }

    /** The message key naming who or what produced an override, for the renderer above. */
    private String sourceKey(DistanceEngine.OverrideSource source) {
        return switch (source) {
            case AFK  -> "status.fixed.source-afk";
            case PING -> "status.fixed.source-ping";
            case REGION -> "status.fixed.source-region";
            case PERMISSION -> "status.fixed.source-permission";
        };
    }

    // Profiles - swap a handful of tuning values wholesale for events or peak
    // hours without hand-editing config.yml mid-event.
    private void sendProfile(CommandSender sender, String[] args) {
        java.util.Set<String> names = new java.util.LinkedHashSet<>();
        names.add("normal");
        names.addAll(config.profiles.keySet());
        String available = String.join(", ", names);

        if (args.length < 2) {
            sender.sendMessage(messages.get("profile.current", "profile", config.activeProfile));
            sender.sendMessage(messages.get("profile.available", "profiles", available));
            return;
        }
        String wanted = args[1].toLowerCase();
        if (!config.applyProfile(wanted, plugin.getLogger())) {
            sender.sendMessage(messages.get("profile.unknown", "profile", args[1], "profiles", available));
            return;
        }
        if (config.pluginEnabled) engine.armSchedule();
        sender.sendMessage(messages.get("profile.applied", "profile", config.activeProfile));
    }

    // Answers "why is my view distance 6 right now?" after the fact, from the
    // engine's ring buffer of applied changes and the reason recorded for each one.
    private void sendHistory(CommandSender sender) {
        List<DistanceEngine.HistoryEntry> entries = engine.getHistory();
        if (entries.isEmpty()) {
            sender.sendMessage(messages.get("history.empty"));
            return;
        }
        sender.sendMessage(messages.get("history.header", "count", entries.size()));
        long now = System.currentTimeMillis();
        for (DistanceEngine.HistoryEntry e : entries) {
            sender.sendMessage(messages.get("history.entry",
                    "ago", formatAgo(now - e.timestamp()),
                    "world", e.world(),
                    "oldSim", e.oldSim(), "newSim", e.newSim(),
                    "oldView", e.oldView(), "newView", e.newView()));
            sender.sendMessage(messages.get("history.reason", "reason", e.reason()));
        }
    }

    private void sendSimulation(CommandSender sender, String worldFilter) {
        List<PlanEntry> plan = engine.computePlan(worldFilter);
        if (plan.isEmpty()) {
            sender.sendMessage(messages.get("simulate.empty"));
            return;
        }
        sender.sendMessage(messages.get("simulate.header",
                "world", worldFilter != null ? worldFilter : "(all worlds)"));
        sender.sendMessage(messages.get("simulate.note"));
        sender.sendMessage(messages.get("simulate.mspt",
                "mspt", String.format("%.2f", msptTracker.getAverageMspt()),
                "stddev", String.format("%.2f", msptTracker.getMsptStdDev())));
        for (PlanEntry e : plan) {
            String arrow = e.wouldApplyNow ? "&a→" : "&8→";
            String changeColor = (e.targetSim == e.currentSim && e.targetView == e.currentView) ? "&7" : "&e";
            sender.sendMessage(messages.get("simulate.entry",
                    "world", e.world, "arrow", arrow, "color", changeColor,
                    "currentSim", e.currentSim, "targetSim", e.targetSim,
                    "currentView", e.currentView, "targetView", e.targetView));
            sender.sendMessage(messages.get("simulate.reason",
                    "reason", e.reason,
                    "verdict", messages.getRaw(e.wouldApplyNow ? "simulate.would-apply" : "simulate.would-not-apply")));
        }
    }

    private void sendMspt(CommandSender sender, String[] args) {
        sender.sendMessage(messages.get("mspt.avg", "mspt", String.format("%.2f", msptTracker.getAverageMspt())));
        sender.sendMessage(messages.get("mspt.tps", "tps", String.format("%.2f", msptTracker.getTps())));
        if (config.msptVarianceEnabled) {
            sender.sendMessage(messages.get("mspt.stddev",
                    "stddev", String.format("%.2f", msptTracker.getMsptStdDev()),
                    "threshold", String.format("%.1f", config.msptVarianceThreshold)));
        }
        // per-world-mspt - the whole point of the feature is being able to name
        // the world responsible, so /vdt mspt is where that has to show up.
        sendPerWorldMspt(sender);

        // DEBUG: show raw Paper tick-time samples backing getAverageMspt()
        if (args.length > 1 && args[1].equalsIgnoreCase("debug")) {
            try {
                long[] tickTimes = Bukkit.getServer().getTickTimes();
                sender.sendMessage(messages.get("mspt.samples", "count", tickTimes == null ? 0 : tickTimes.length));
                if (tickTimes != null && tickTimes.length > 0) {
                    double min = Double.MAX_VALUE, max = 0;
                    for (long t : tickTimes) {
                        double ms = t / 1_000_000.0;
                        min = Math.min(min, ms);
                        max = Math.max(max, ms);
                    }
                    sender.sendMessage(messages.get("mspt.minmax",
                            "min", String.format("%.2f", min), "max", String.format("%.2f", max)));
                    StringBuilder last = new StringBuilder();
                    int from = Math.max(0, tickTimes.length - 10);
                    for (int i = from; i < tickTimes.length; i++) {
                        last.append(String.format("%.1f", tickTimes[i] / 1_000_000.0)).append(" ");
                    }
                    sender.sendMessage(messages.get("mspt.last10", "values", last.toString().trim()));
                }
            } catch (Throwable t) {
                sender.sendMessage(messages.get("mspt.unavailable", "error", String.valueOf(t.getMessage())));
            }
        }
    }

    // -------------------------------------------------------------------------
    // Shared helpers
    // -------------------------------------------------------------------------

    private boolean requirePermission(CommandSender sender, String permission) {
        if (sender.hasPermission(permission)) return true;
        sender.sendMessage(messages.get("no-permission"));
        return false;
    }

    /** Checks a distance typed by an admin against the range Minecraft accepts. */
    private boolean validDistance(CommandSender sender, String raw, int parsed) {
        if (parsed >= DistanceEngine.MIN_DISTANCE && parsed <= DistanceEngine.MAX_DISTANCE) return true;
        sender.sendMessage(messages.get("invalid-range",
                "value", raw,
                "min", DistanceEngine.MIN_DISTANCE,
                "max", DistanceEngine.MAX_DISTANCE));
        return false;
    }

    private void applyOverride(CommandSender sender, String worldName,
                               int simDist, int viewDist, int durationMinutes, String label) {
        // Nothing below may run with an out-of-range value: applyOverride() registers the
        // override BEFORE applying it, so a value the Bukkit setter rejects does not just
        // fail once - it stays in the map and checkWorld() throws on it again every cycle,
        // stopping the engine until /vdt reload. The command therefore refuses outright
        // rather than clamping, so the admin is told what happened instead of silently
        // getting a different number than they typed.
        List<World> targets = new ArrayList<>();
        if (worldName != null) {
            World w = Bukkit.getWorld(worldName);
            if (w == null) { sender.sendMessage(messages.get("world-not-found", "world", worldName)); return; }
            targets.add(w);
        } else {
            targets.addAll(Bukkit.getWorlds());
        }

        for (World w : targets) {
            int s = simDist  >= 0 ? simDist  : w.getSimulationDistance();
            int v = viewDist >= 0 ? viewDist : w.getViewDistance();
            if (v < s) {
                // Silently clamping here was confusing - an admin running
                // /vdt viewdistance 5 while sim is 8 would see nothing happen and no explanation.
                sender.sendMessage(messages.get("override.view-below-sim",
                        "world", w.getName(), "view", v, "sim", s));
                v = s;
            }

            if (durationMinutes > 0) {
                long expiry = engine.getTickCounter() + (long) durationMinutes * 60 * 20;
                engine.setTemporaryOverride(w.getName(), s, v, expiry);
            } else {
                // This used to call clearTemporaryOverride() and just apply the value once,
                // so the automatic engine would silently start drifting away from it on the very
                // next check cycle - despite the message below claiming it's "permanent until
                // reload". Register it as a non-expiring override instead, so checkWorld() keeps
                // re-applying it every cycle until /vdt reload actually clears it.
                engine.setTemporaryOverride(w.getName(), s, v, Long.MAX_VALUE);
            }
            engine.applyDistances(w, s, v, true, "manual /vdt command by " + sender.getName());
        }
        sender.sendMessage(durationMinutes > 0
                ? messages.get("override.applied-temporary", "label", label, "minutes", durationMinutes)
                : messages.get("override.applied-permanent", "label", label));
    }

    // /vdt pregen - manual control over the same engine the automatic
    // zero-player trigger drives, deliberately not a second implementation.
    private void handlePregen(CommandSender sender, String[] args) {
        PreGenerator pregen = engine.preGenerator();

        String sub = args.length > 1 ? args[1].toLowerCase() : "status";

        // Idle-pregeneration.enabled only controls whether runs start on their own. Refusing
        // an explicit command because of it would mean the plugin second-guessing an operator
        // who already said what they wanted; the hint is enough. Applies to "schedule" too:
        // maybeAutoStart() is what resumes a run interrupted by a crash or reboot, and it is
        // gated on this same flag - a scheduled run left it off has nothing to bring it back.
        if (!config.pregenEnabled && (sub.equals("start") || sub.equals("schedule"))) {
            sender.sendMessage(messages.get("pregen.auto-disabled"));
        }

        switch (sub) {
            case "start" -> {
                if (args.length < 3) { sender.sendMessage(messages.get("pregen.usage-start")); return; }
                World world = Bukkit.getWorld(args[2]);
                if (world == null) {
                    sender.sendMessage(messages.get("world-not-found", "world", args[2]));
                    return;
                }
                int radius = args.length > 3 ? parseInt(args[3], -1) : config.pregenAutoRadius;
                if (radius < 1) { sender.sendMessage(messages.get("pregen.usage-start")); return; }

                // Centre on the world spawn unless the sender asks for their own position.
                // Made explicit rather than inferred from context: a command whose centre
                // silently depends on who typed it is the kind of thing that quietly
                // generates the wrong 4000 blocks.
                int cx, cz;
                // Reading the sender's own position is legal even on Folia: a player's
                // command runs on that player's region thread, and the branch is guarded on
                // the sender actually being a player - the console never reaches it.
                if (hasFlag(args, "--here") && sender instanceof Player player) {
                    cx = player.getLocation().getBlockX() >> 4;
                    cz = player.getLocation().getBlockZ() >> 4;
                } else {
                    cx = world.getSpawnLocation().getBlockX() >> 4;
                    cz = world.getSpawnLocation().getBlockZ() >> 4;
                }

                String error = pregen.start(world, cx, cz, radius);
                if (error != null) {
                    sender.sendMessage(messages.get("pregen.start-failed", "reason", error));
                    return;
                }
                // respect-world-border - start() clamps the radius silently, since a
                // clamp is not a failure. What was actually accepted, not what was requested,
                // is what belongs in the confirmation - the requested number is still worth
                // showing so an admin who typed 1000 does not think 500 was what they asked for.
                if (pregen.radius() < radius) {
                    sender.sendMessage(messages.get("pregen.border-clamped",
                            "requested", radius, "actual", pregen.radius()));
                }
                sender.sendMessage(messages.get("pregen.started",
                        "world", world.getName(), "radius", pregen.radius(),
                        "blocks", pregen.radius() * 16,
                        "chunks", String.format(java.util.Locale.ROOT, "%,d", pregen.totalChunks())));
                // A radius is entered in chunks but squares into the actual workload, so the
                // gap between "1000" and four million chunks is easy to miss until it is far
                // too late. Naming it up front is cheaper than a cancelled run tomorrow.
                if (pregen.totalChunks() > 250_000) {
                    sender.sendMessage(messages.get("pregen.large-warning",
                            "chunks", String.format(java.util.Locale.ROOT, "%,d", pregen.totalChunks())));
                }
            }
            case "schedule" -> handlePregenSchedule(sender, args, pregen);
            case "pause" -> {
                if (!pregen.isRunning()) { sender.sendMessage(messages.get("pregen.not-running")); return; }
                pregen.pause();
                sender.sendMessage(messages.get("pregen.paused"));
            }
            case "resume" -> {
                if (!pregen.isRunning()) { sender.sendMessage(messages.get("pregen.not-running")); return; }
                if (!pregen.resume()) {
                    sender.sendMessage(messages.get("pregen.already-running"));
                    return;
                }
                sender.sendMessage(messages.get("pregen.resumed"));
            }
            case "stop" -> {
                if (!pregen.isRunning()) { sender.sendMessage(messages.get("pregen.not-running")); return; }
                pregen.stop();
                sender.sendMessage(messages.get("pregen.stopped"));
            }
            case "cancel" -> {
                if (!pregen.isRunning()) { sender.sendMessage(messages.get("pregen.not-running")); return; }
                // FIX vs. the original design: deleting hours of progress on a single
                // mistyped word is not a thing a command should do quietly. "stop" keeps
                // the progress, "cancel" throws it away and therefore asks first.
                if (!hasFlag(args, "--confirm")) {
                    sender.sendMessage(messages.get("pregen.cancel-confirm",
                            "processed", pregen.processedCount(), "total", pregen.totalChunks()));
                    return;
                }
                pregen.cancel();
                sender.sendMessage(messages.get("pregen.cancelled"));
            }
            default -> sendPregenStatus(sender, pregen);
        }
    }

    /**
     * A one-off future start, at a clock time instead of "whenever the server is empty".
     * Recurs daily until cancelled; see PreGenerator#scheduleStart for what still throttles
     * the run itself once it fires.
     */
    private void handlePregenSchedule(CommandSender sender, String[] args, PreGenerator pregen) {
        if (args.length == 2) {
            sendScheduleStatus(sender, pregen, true);
            return;
        }
        if (args[2].equalsIgnoreCase("cancel")) {
            if (!pregen.hasScheduledStart()) { sender.sendMessage(messages.get("pregen.schedule-none")); return; }
            pregen.cancelScheduledStart();
            sender.sendMessage(messages.get("pregen.schedule-cancelled"));
            return;
        }
        if (args.length < 5) { sender.sendMessage(messages.get("pregen.usage-schedule")); return; }

        World world = Bukkit.getWorld(args[2]);
        if (world == null) {
            sender.sendMessage(messages.get("world-not-found", "world", args[2]));
            return;
        }
        int radius = parseInt(args[3], -1);
        if (radius < 1) { sender.sendMessage(messages.get("pregen.usage-schedule")); return; }

        java.time.LocalTime time;
        try {
            time = java.time.LocalTime.parse(args[4]);
        } catch (java.time.format.DateTimeParseException e) {
            sender.sendMessage(messages.get("pregen.usage-schedule"));
            return;
        }

        pregen.scheduleStart(world.getName(), radius, time);
        long remaining = Math.max(pregen.scheduledFireAtEpochMilli() - System.currentTimeMillis(), 0) / 1000;
        sender.sendMessage(messages.get("pregen.schedule-set",
                "world", world.getName(), "radius", radius, "time", args[4],
                "eta", formatDuration(remaining)));
    }

    /** Prints the armed schedule, if any; "pregen.schedule-none" only when the caller wants it said. */
    private void sendScheduleStatus(CommandSender sender, PreGenerator pregen, boolean announceNone) {
        if (!pregen.hasScheduledStart()) {
            if (announceNone) sender.sendMessage(messages.get("pregen.schedule-none"));
            return;
        }
        long remaining = Math.max(pregen.scheduledFireAtEpochMilli() - System.currentTimeMillis(), 0) / 1000;
        sender.sendMessage(messages.get("pregen.schedule-status",
                "world", pregen.scheduledWorldName(), "radius", pregen.scheduledRadius(),
                "eta", formatDuration(remaining)));
    }

    private void sendPregenStatus(CommandSender sender, PreGenerator pregen) {
        sender.sendMessage(messages.get("pregen.status-header"));
        // Silent when nothing is scheduled - most servers never touch this, and a status
        // command that always reports on a feature nobody enabled is just noise.
        sendScheduleStatus(sender, pregen, false);
        if (!pregen.isRunning()) {
            sender.sendMessage(messages.get("pregen.not-running"));
            return;
        }
        sender.sendMessage(messages.get("pregen.status-world",
                "world", pregen.world(), "radius", pregen.radius(),
                "centerX", pregen.centerChunkX(), "centerZ", pregen.centerChunkZ()));
        sender.sendMessage(messages.get("pregen.status-progress",
                "processed", pregen.processedCount(), "total", pregen.totalChunks(),
                "percent", String.format(java.util.Locale.ROOT, "%.1f", pregen.percentComplete()),
                "generated", pregen.generatedCount(), "existing", pregen.alreadyPresentCount()));

        // Both rates, because they differ by two orders of magnitude and a single blended
        // number told people a four-hour run would take two minutes. The ETA follows the
        // generation rate alone; see PreGenerator#etaSeconds().
        long eta = pregen.etaSeconds();
        sender.sendMessage(messages.get("pregen.status-rate",
                "generating", String.format(java.util.Locale.ROOT, "%.1f", pregen.generationRate()),
                "skipping",   String.format(java.util.Locale.ROOT, "%.0f", pregen.skipRate()),
                "eta", eta < 0 ? messages.getRaw("pregen.eta-unknown") : formatDuration(eta)));

        if (pregen.isPaused()) {
            sender.sendMessage(messages.get("pregen.status-paused", "reason", pregen.pauseReason()));
        }
    }

    /** "2h 14m" / "3m 20s" / "45s" - for the pre-generation ETA. */
    private String formatDuration(long seconds) {
        if (seconds < 60) return seconds + "s";
        long minutes = seconds / 60;
        if (minutes < 60) return minutes + "m " + (seconds % 60) + "s";
        long hours = minutes / 60;
        if (hours < 24) return hours + "h " + (minutes % 60) + "m";
        return (hours / 24) + "d " + (hours % 24) + "h";
    }

    // /vdt diagnose send | send confirm | delete <id> | reports
    private final java.util.Map<String, Long> pendingSend = new java.util.concurrent.ConcurrentHashMap<>();

    private void handleReports(CommandSender sender, String sub, String[] args) {
        var reports = plugin.reports();
        String who = sender.getName();
        switch (sub) {
            case "send" -> {
                boolean confirm = args.length > 2 && args[2].equalsIgnoreCase("confirm");
                if (!confirm) {
                    var built = reports.preview();
                    if (built == null) {
                        sender.sendMessage(messages.get("diagnose.send-nothing"));
                        return;
                    }
                    pendingSend.put(who, System.currentTimeMillis() + 60_000L);
                    sender.sendMessage(messages.get("diagnose.send-preview",
                            "lines", built.lines(), "size", String.format("%.0f", built.gz().length / 1024.0),
                            "worlds", built.worlds(), "url", config.reportUrl, "privacy", reports.privacyUrl()));
                    try {
                        long minutes = java.time.Duration.between(java.time.Instant.parse(built.first()),
                                java.time.Instant.parse(built.last())).toMinutes();
                        if (minutes < 30) {
                            sender.sendMessage(messages.get("diagnose.send-short", "minutes", minutes));
                        }
                    } catch (Exception ignored) {
                        // ohne lesbare Zeiten keine Warnung
                    }
                    sender.sendMessage(messages.get("diagnose.send-confirm-hint"));
                    return;
                }
                Long until = pendingSend.remove(who);
                if (until == null || until < System.currentTimeMillis()) {
                    sender.sendMessage(messages.get("diagnose.send-expired"));
                    return;
                }
                sender.sendMessage(messages.get("diagnose.send-sending"));
                reports.send("manual", r -> {
                    if (r.ok()) {
                        sender.sendMessage(messages.get("diagnose.send-ok", "url", r.readUrl()));
                        sender.sendMessage(messages.get("diagnose.send-ok-delete", "id", r.id(), "key", r.deleteKey()));
                    } else {
                        sender.sendMessage(messages.get("diagnose.send-failed", "error", r.error()));
                    }
                });
            }
            case "delete" -> {
                if (args.length < 3) {
                    sender.sendMessage(messages.get("diagnose.delete-usage"));
                    return;
                }
                String id = args[2];
                reports.delete(id, err -> sender.sendMessage(err == null
                        ? messages.get("diagnose.delete-ok", "id", id)
                        : messages.get("diagnose.delete-failed", "error", err)));
            }
            default -> {
                var all = reports.store().list();
                if (all.isEmpty()) {
                    sender.sendMessage(messages.get("diagnose.reports-none"));
                    return;
                }
                sender.sendMessage(messages.get("diagnose.reports-header"));
                for (var e : all) {
                    sender.sendMessage(messages.get("diagnose.reports-line",
                            "time", java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
                                    .format(java.time.LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(e.time()), java.time.ZoneId.systemDefault())),
                            "id", e.id(), "kind", e.kind(), "url", e.readUrl()));
                }
            }
        }
    }

    private void sendHelp(CommandSender s) {
        s.sendMessage(messages.get("help.header"));
        s.sendMessage(messages.get("help.reload"));
        s.sendMessage(messages.get("help.status"));
        s.sendMessage(messages.get("help.simulate"));
        s.sendMessage(messages.get("help.history"));
        s.sendMessage(messages.get("help.analyze"));
        s.sendMessage(messages.get("help.doctor"));
        s.sendMessage(messages.get("help.diagnose"));
        s.sendMessage(messages.get("help.simulationdistance"));
        s.sendMessage(messages.get("help.viewdistance"));
        s.sendMessage(messages.get("help.toggle"));
        s.sendMessage(messages.get("help.mspt"));
        s.sendMessage(messages.get("help.preset", "presets", String.join("|", ConfigPresets.PRESETS.keySet())));
        s.sendMessage(messages.get("help.profile"));
        s.sendMessage(messages.get("help.pregen"));
        s.sendMessage(messages.get("help.update"));
    }

    /** Human-readable "how long ago", used by /vdt history. */
    private String formatAgo(long millis) {
        long seconds = Math.max(millis / 1000, 0);
        if (seconds < 60) return seconds + "s ago";
        long minutes = seconds / 60;
        if (minutes < 60) return minutes + "m ago";
        long hours = minutes / 60;
        if (hours < 24)   return hours + "h " + (minutes % 60) + "m ago";
        return (hours / 24) + "d " + (hours % 24) + "h ago";
    }

    private boolean hasFlag(String[] args, String flag) {
        for (int i = 1; i < args.length; i++) {
            if (args[i].equalsIgnoreCase(flag)) return true;
        }
        return false;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 1)
            return filterStart(args[0], "reload","status","history","analyze","doctor","diagnose","simulate","simulationdistance","viewdistance","enable","disable","mspt","preset","profile","pregen","update");
        if (args.length == 2 && args[0].equalsIgnoreCase("profile")) {
            List<String> names = new ArrayList<>();
            names.add("normal");
            names.addAll(config.profiles.keySet());
            return filterStart(args[1], names.toArray(new String[0]));
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("preset"))
            return filterStart(args[1], ConfigPresets.PRESETS.keySet().toArray(new String[0]));
        if (args.length == 2 && (args[0].equalsIgnoreCase("simulationdistance") || args[0].equalsIgnoreCase("viewdistance")))
            return filterStart(args[1], "2","4","6","8","10","12","16");
        if (args.length == 3 && (args[0].equalsIgnoreCase("simulationdistance") || args[0].equalsIgnoreCase("viewdistance"))) {
            List<String> worlds = new ArrayList<>();
            Bukkit.getWorlds().forEach(w -> worlds.add(w.getName()));
            worlds.add("--duration");
            return filterStart(args[2], worlds.toArray(new String[0]));
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("status"))
            return filterStart(args[1], "--weight", "--fixed");
        if (args.length == 2 && args[0].equalsIgnoreCase("diagnose"))
            return filterStart(args[1], "on", "off", "status", "note", "send", "delete", "reports");
        if (args.length == 3 && args[0].equalsIgnoreCase("diagnose") && args[1].equalsIgnoreCase("send"))
            return filterStart(args[2], "confirm");
        if (args.length == 3 && args[0].equalsIgnoreCase("diagnose") && args[1].equalsIgnoreCase("delete")) {
            List<String> ids = new ArrayList<>();
            plugin.reports().store().list().forEach(e -> ids.add(e.id()));
            return filterStart(args[2], ids.toArray(new String[0]));
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("update"))
            return filterStart(args[1], "download");
        if (args.length == 2 && args[0].equalsIgnoreCase("pregen"))
            return filterStart(args[1], "start", "pause", "resume", "stop", "cancel", "schedule", "status");
        if (args.length == 3 && args[0].equalsIgnoreCase("pregen") && args[1].equalsIgnoreCase("start")) {
            List<String> worlds = new ArrayList<>();
            Bukkit.getWorlds().forEach(w -> worlds.add(w.getName()));
            return filterStart(args[2], worlds.toArray(new String[0]));
        }
        if (args.length == 4 && args[0].equalsIgnoreCase("pregen") && args[1].equalsIgnoreCase("start"))
            return filterStart(args[3], "100", "250", "500", "1000");
        if (args.length == 5 && args[0].equalsIgnoreCase("pregen") && args[1].equalsIgnoreCase("start"))
            return filterStart(args[4], "--here");
        if (args.length == 3 && args[0].equalsIgnoreCase("pregen") && args[1].equalsIgnoreCase("cancel"))
            return filterStart(args[2], "--confirm");
        if (args.length == 3 && args[0].equalsIgnoreCase("pregen") && args[1].equalsIgnoreCase("schedule")) {
            List<String> options = new ArrayList<>();
            options.add("cancel");
            Bukkit.getWorlds().forEach(w -> options.add(w.getName()));
            return filterStart(args[2], options.toArray(new String[0]));
        }
        if (args.length == 4 && args[0].equalsIgnoreCase("pregen") && args[1].equalsIgnoreCase("schedule")
                && !args[2].equalsIgnoreCase("cancel"))
            return filterStart(args[3], "100", "250", "500", "1000");
        if (args.length == 5 && args[0].equalsIgnoreCase("pregen") && args[1].equalsIgnoreCase("schedule")
                && !args[2].equalsIgnoreCase("cancel"))
            return filterStart(args[4], "04:00", "05:00", "06:00");
        if (args.length == 2 && args[0].equalsIgnoreCase("simulate")) {
            List<String> worlds = new ArrayList<>();
            Bukkit.getWorlds().forEach(w -> worlds.add(w.getName()));
            return filterStart(args[1], worlds.toArray(new String[0]));
        }
        return Collections.emptyList();
    }

    private int parseDuration(String[] args) {
        for (int i = 0; i < args.length - 1; i++) {
            if (args[i].equalsIgnoreCase("--duration")) return parseInt(args[i + 1], 0);
        }
        return 0;
    }

    private List<String> filterStart(String input, String... options) {
        List<String> result = new ArrayList<>();
        for (String o : options) if (o.toLowerCase().startsWith(input.toLowerCase())) result.add(o);
        return result;
    }

    /**
     * Reports what the server's own history says about its settings.
     *
     * Suggestions only - nothing here changes a value. Each finding names the option and the
     * observation behind it, so an admin can disagree with the reasoning rather than having to
     * take a number on trust.
     */
    private void sendAnalysis(CommandSender sender) {
        List<ConfigAnalyzer.Finding> findings = new ConfigAnalyzer(config).analyse(
                engine.getMsptChunkSamples(), engine.getHistory(), engine.getTickCounter());

        sender.sendMessage(messages.get("analyze.header"));
        for (ConfigAnalyzer.Finding f : findings) {
            // Some findings are about the server rather than about one setting; those carry
            // "-" as their option and would otherwise render as "! - - text".
            boolean named = !"-".equals(f.option());
            String key = switch (f.severity()) {
                case PROBLEM -> named ? "analyze.problem" : "analyze.problem-general";
                case SUGGESTION -> named ? "analyze.suggestion" : "analyze.suggestion-general";
                case FINE -> "analyze.fine";
            };
            sender.sendMessage(messages.get(key, "option", f.option(), "suggestion", f.suggestion()));
            sender.sendMessage(messages.get("analyze.because", "because", f.because()));
        }
        sender.sendMessage(messages.get("analyze.footer"));
    }

    /**
     * One look at everything that commonly goes wrong, for a bug report or a first install.
     * Reads state only, changes nothing. Each line is OK, a warning, or a problem, and says
     * what to do about it.
     */
    private void sendDoctor(CommandSender sender) {
        List<String[]> lines = new ArrayList<>();   // {level, text}

        // Platform
        boolean paper = classExists("com.destroystokyo.paper.PaperConfig") || classExists("io.papermc.paper.configuration.Configuration");
        lines.add(new String[]{"ok", "Platform: " + Bukkit.getName() + " " + Bukkit.getMinecraftVersion()
                + ", " + plugin.scheduler().platformName()});
        if (!paper) {
            lines.add(new String[]{"warn", "Not running on Paper. Per-player distances, pre-generation and"
                    + " pre-loading are off, and MSPT is read more coarsely."});
        }
        if (plugin.scheduler().isFolia()) {
            int regions = msptTracker.freshRegionReadings();
            lines.add(new String[]{"ok", regions > 0
                    ? "MSPT and TPS: worst of " + regions + " player region reading(s); no tick variance on Folia"
                    : "MSPT and TPS: no players online, reading the global region; no tick variance on Folia"});
        }

        // Master switch and thresholds
        if (!config.pluginEnabled) {
            lines.add(new String[]{"warn", "The plugin is disabled (enabled: false or /vdt disable). Nothing is adjusted."});
        }
        if (config.increaseMsptThreshold >= config.decreaseMsptThreshold) {
            lines.add(new String[]{"problem", "increase-mspt-threshold (" + config.increaseMsptThreshold
                    + ") is not below decrease-mspt-threshold (" + config.decreaseMsptThreshold
                    + "). Distances will flip up and down. Keep a gap of at least 5 ms."});
        } else {
            lines.add(new String[]{"ok", "MSPT thresholds: up below " + config.increaseMsptThreshold
                    + " ms, down above " + config.decreaseMsptThreshold + " ms."});
        }

        // Per-world limits
        for (var entry : config.worldSettingsMap.entrySet()) {
            String name = entry.getKey();
            var ws = entry.getValue();
            if (ws.minSimDistance > ws.maxSimDistance || ws.minViewDistance > ws.maxViewDistance) {
                lines.add(new String[]{"problem", "World '" + name + "' has a minimum above its maximum"
                        + " (sim " + ws.minSimDistance + "-" + ws.maxSimDistance
                        + ", view " + ws.minViewDistance + "-" + ws.maxViewDistance + ")."});
            }
            if (!"default".equals(name) && Bukkit.getWorld(name) == null) {
                lines.add(new String[]{"warn", "World '" + name + "' is configured but not loaded. Check the spelling."});
            }
        }

        // Other plugins writing distances
        var contested = engine.contestedWorldNames();
        if (contested.isEmpty()) {
            lines.add(new String[]{"ok", "No other plugin is overwriting view or simulation distance."});
        } else {
            List<String> writers = DistanceWriterScanner.candidates(plugin.getDataFolder().getParentFile());
            writers.removeIf(n -> n.equals(plugin.getName()));
            lines.add(new String[]{"problem", "Another plugin keeps overwriting " + String.join(", ", contested)
                    + ", so those worlds are left alone." + (writers.isEmpty() ? ""
                    : " Possible culprits: " + String.join(", ", writers) + ".")});
        }

        // Per-world MSPT
        if (config.perWorldMsptEnabled) {
            PerWorldMsptTracker perWorld = engine.perWorldMspt();
            lines.add(new String[]{perWorld.isActive() ? "ok" : "warn", "Per-world MSPT: " + perWorld.describe()});
        }

        // Memory
        double free = MemoryMonitor.freePercent();
        lines.add(new String[]{free < 15.0 ? "warn" : "ok", String.format("Free heap: %.0f%% of %d MB", free, MemoryMonitor.maxMb())
                + (free < 15.0 ? ". Increases are blocked until more is free." : ".")});

        // PlaceholderAPI
        lines.add(new String[]{"ok", "PlaceholderAPI: " + (Bukkit.getPluginManager().getPlugin("PlaceholderAPI") != null
                ? "hooked, placeholders start with %viewdistancetweaks_" : "not installed (optional)")});

        // Updates
        if (updateChecker == null || updateChecker.getLatestVersion() == null) {
            lines.add(new String[]{"warn", "No update check has run yet. /vdt update checks now."});
        } else if (updateChecker.isNewerAvailable()) {
            lines.add(new String[]{"warn", "Version " + updateChecker.getLatestVersion() + " is out, this is "
                    + updateChecker.currentVersion() + ". /vdt update download fetches it."});
        } else {
            lines.add(new String[]{"ok", "Up to date (" + updateChecker.currentVersion() + ")."});
        }

        sender.sendMessage(messages.get("doctor.header"));
        int problems = 0;
        for (String[] line : lines) {
            if (line[0].equals("problem")) problems++;
            sender.sendMessage(messages.get("doctor." + line[0], "text", line[1]));
        }
        sender.sendMessage(problems == 0 ? messages.get("doctor.footer-ok")
                : messages.get("doctor.footer-problems", "count", String.valueOf(problems)));
    }

    private static boolean classExists(String name) {
        try {
            Class.forName(name);
            return true;
        } catch (ClassNotFoundException e) {
            return false;
        }
    }

    /** Per-world breakdown for /vdt mspt. Says why it has nothing to show when it does not. */
    private void sendPerWorldMspt(CommandSender sender) {
        PerWorldMsptTracker perWorld = engine.perWorldMspt();
        List<WorldMsptSample> samples = perWorld.samples();

        if (samples.isEmpty()) {
            // "disabled", "warming up", or the reason it could not start - an admin who
            // turned this on and sees nothing needs to be told which of those it is.
            sender.sendMessage(messages.get("mspt.perworld.state", "state", perWorld.describe()));
            return;
        }

        sender.sendMessage(messages.get("mspt.perworld.header", "source", perWorld.describe()));

        double globalMspt = msptTracker.getAverageMspt();
        // Taken from the engine rather than counted here: this listing explains the factor
        // the engine is applying right now, and a world that emptied since the last refresh
        // would otherwise make the two disagree on screen.
        int activeWorlds = engine.getActiveWorlds();

        for (WorldMsptSample sample : samples) {
            String flags = "";
            if (!sample.exact())    flags += messages.get("mspt.perworld.estimated");
            if (sample.overBudget()) flags += messages.get("mspt.perworld.over");

            sender.sendMessage(messages.get("mspt.perworld.entry",
                    "world", sample.world().getName(),
                    "mspt",  String.format("%.2f", sample.mspt()),
                    "share", String.format("%.0f", sample.shareOfTotal() * 100.0),
                    "flags", flags));

            // Only worth a second line when attribution actually moved the figure this
            // world is judged by - otherwise it just repeats the server-wide number.
            double factor = perWorld.attributionFactor(sample.world(), activeWorlds);
            if (factor != 1.0) {
                sender.sendMessage(messages.get("mspt.perworld.judged",
                        "effective", String.format("%.2f", globalMspt * factor),
                        "factor",    String.format("%.2f", factor)));
            }
        }
    }

}
