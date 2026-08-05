package de.empireblocks.viewDistanceTweaks.command;

import de.empireblocks.viewDistanceTweaks.ViewDistanceTweaks;
import de.empireblocks.viewDistanceTweaks.config.ConfigPresets;
import de.empireblocks.viewDistanceTweaks.config.VdtConfig;
import de.empireblocks.viewDistanceTweaks.config.WorldSettings;
import de.empireblocks.viewDistanceTweaks.engine.DistanceEngine;
import de.empireblocks.viewDistanceTweaks.engine.MsptTracker;
import de.empireblocks.viewDistanceTweaks.engine.PlanEntry;
import de.empireblocks.viewDistanceTweaks.integration.UpdateChecker;
import static de.empireblocks.viewDistanceTweaks.util.TextUtil.colorize;
import static de.empireblocks.viewDistanceTweaks.util.TextUtil.parseInt;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/** Handles /vdt and its subcommands, plus tab-completion. */
public final class VdtCommand implements CommandExecutor, TabCompleter {

    private final ViewDistanceTweaks plugin;
    private final VdtConfig          config;
    private final MsptTracker        msptTracker;
    private final DistanceEngine     engine;
    private final UpdateChecker      updateChecker;

    public VdtCommand(ViewDistanceTweaks plugin, VdtConfig config, MsptTracker msptTracker,
                       DistanceEngine engine, UpdateChecker updateChecker) {
        this.plugin = plugin;
        this.config = config;
        this.msptTracker = msptTracker;
        this.engine = engine;
        this.updateChecker = updateChecker;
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
                // FIX: apply the reloaded per-player-fixed-view settings straight away —
                // enabling/disabling the feature or changing permission-prefix used to only
                // take effect on the next sweep, which made reload look like it did nothing.
                engine.applyPerPlayerFixedView();
                sender.sendMessage(colorize("&aConfiguration reloaded."));
            }
            case "status" -> {
                if (!requirePermission(sender, "viewdistancetweaks.vdt.command.status")) return true;
                boolean showWeight = args.length > 1 && args[1].equalsIgnoreCase("--weight");
                sender.sendMessage(colorize("&6=== ViewDistanceTweaks Status ==="));
                sender.sendMessage(colorize("&7Mode: &f" + config.adjustmentMode
                        + " &7| MSPT: &f" + String.format("%.2f", msptTracker.getAverageMspt())
                        + " &7| TPS: &f" + String.format("%.2f", msptTracker.getTps())
                        + " &7| Active: &f" + config.pluginEnabled));

                // MSPT variance line
                if (config.msptVarianceEnabled) {
                    if (msptTracker.hasEnoughVarianceSamples()) {
                        double stddev = msptTracker.getMsptStdDev();
                        boolean unstable = stddev > config.msptVarianceThreshold;
                        String color = unstable ? "&c" : (stddev > config.msptVarianceThreshold * 0.6 ? "&e" : "&a");
                        sender.sendMessage(colorize("&7MSPT variance (stddev): " + color + String.format("%.2fms", stddev)
                                + " &7(threshold: &f" + String.format("%.1fms", config.msptVarianceThreshold) + "&7)"
                                + (unstable ? " &c⚠ unstable" : "")));
                    } else {
                        sender.sendMessage(colorize("&7MSPT variance: &8not enough samples yet"));
                    }
                }

                if (engine.isStartupGraceActive()) {
                    long remaining = Math.max(engine.getStartupGraceEndTick() - engine.getTickCounter(), 0) / 20;
                    sender.sendMessage(colorize("&e⏳ Startup grace active: &f" + remaining + "s remaining"
                            + " &7(sim=" + config.startupGraceSim + ", view=" + config.startupGraceView + ")"));
                }
                String latestVersion = updateChecker.getLatestVersion();
                if (latestVersion != null && !latestVersion.equals(plugin.getDescription().getVersion())) {
                    sender.sendMessage(colorize("&eUpdate available: &f" + latestVersion
                            + " &e→ modrinth.com/project/" + ViewDistanceTweaks.MODRINTH_PROJECT_ID));
                }
                for (World w : Bukkit.getWorlds()) {
                    WorldSettings ws = config.getSettings(w.getName());
                    int[] c = engine.countChunks(w, ws);
                    String line = String.format("&e%s &7| Sim: &f%d &7| View: &f%d &7| Ticking: &f%d &7| Non-Ticking: &f%d",
                            w.getName(), w.getSimulationDistance(), w.getViewDistance(), c[0], c[1]);
                    if (showWeight) line += " &7| Weight: &f" + ws.chunkWeight;
                    long ticksUntil = engine.getTicksUntilNextCheck(w.getName());
                    if (ticksUntil >= 0) {
                        int interval = ws.effectiveTicksPerCheck(config);
                        line += String.format(" &7| Next check: &f%ds%s", ticksUntil / 20,
                                ws.ticksPerCheck > 0 ? " &8(override: " + interval + "t)" : "");
                    }
                    sender.sendMessage(colorize(line));
                }
            }
            case "simulate" -> {
                if (!requirePermission(sender, "viewdistancetweaks.vdt.command.simulate")) return true;
                if (!config.pluginEnabled) {
                    sender.sendMessage(colorize("&cPlugin is disabled — enable it first (/vdt enable) to simulate a check."));
                    return true;
                }
                String worldFilter = args.length > 1 ? args[1] : null;
                if (worldFilter != null && Bukkit.getWorld(worldFilter) == null) {
                    sender.sendMessage(colorize("&cWorld not found: " + worldFilter));
                    return true;
                }
                List<PlanEntry> plan = engine.computePlan(worldFilter);
                if (plan.isEmpty()) {
                    sender.sendMessage(colorize("&7Nothing to simulate (no worlds matched)."));
                    return true;
                }
                sender.sendMessage(colorize("&6=== /vdt simulate " + (worldFilter != null ? worldFilter : "(all worlds)") + " ==="));
                sender.sendMessage(colorize("&7This shows what the NEXT check would compute. Nothing is applied."));
                double stddev = msptTracker.getMsptStdDev();
                sender.sendMessage(colorize(String.format("&7Current MSPT: &f%.2f &7| stddev: &f%.2f",
                        msptTracker.getAverageMspt(), stddev)));
                for (PlanEntry e : plan) {
                    String arrow = e.wouldApplyNow ? "&a→" : "&8→";
                    String changeColor = (e.targetSim == e.currentSim && e.targetView == e.currentView) ? "&7" : "&e";
                    sender.sendMessage(colorize(String.format("&e%s &7| Sim: &f%d %s %s%d &7| View: &f%d %s %s%d",
                            e.world,
                            e.currentSim, arrow, changeColor, e.targetSim,
                            e.currentView, arrow, changeColor, e.targetView)));
                    sender.sendMessage(colorize("  &8" + e.reason
                            + (e.wouldApplyNow ? " &a[would apply]" : " &8[not yet / no change]")));
                }
            }
            case "simulationdistance" -> {
                if (!requirePermission(sender, "viewdistancetweaks.vdt.command.simulationdistance")) return true;
                if (args.length < 2) {
                    sender.sendMessage(colorize("&cUsage: /vdt simulationdistance <value> [world] [--duration <min>]")); return true;
                }
                int dist = parseInt(args[1], -1);
                if (dist < 2) { sender.sendMessage(colorize("&cInvalid value (minimum 2).")); return true; }
                String worldName = args.length > 2 && !args[2].startsWith("--") ? args[2] : null;
                applyOverride(sender, worldName, dist, -1, parseDuration(args), "Simulation distance");
            }
            case "viewdistance" -> {
                if (!requirePermission(sender, "viewdistancetweaks.vdt.command.viewdistance")) return true;
                if (args.length < 2) {
                    sender.sendMessage(colorize("&cUsage: /vdt viewdistance <value> [world] [--duration <min>]")); return true;
                }
                int dist = parseInt(args[1], -1);
                if (dist < 2) { sender.sendMessage(colorize("&cInvalid value (minimum 2).")); return true; }
                String worldName = args.length > 2 && !args[2].startsWith("--") ? args[2] : null;
                applyOverride(sender, worldName, -1, dist, parseDuration(args), "View distance");
            }
            case "enable" -> {
                if (!requirePermission(sender, "viewdistancetweaks.vdt.command.reload")) return true;
                config.pluginEnabled = true;
                engine.armSchedule();
                sender.sendMessage(colorize("&aPlugin enabled."));
            }
            case "disable" -> {
                if (!requirePermission(sender, "viewdistancetweaks.vdt.command.reload")) return true;
                config.pluginEnabled = false;
                sender.sendMessage(colorize("&cPlugin disabled."));
            }
            case "mspt" -> {
                sender.sendMessage(colorize("&7MSPT (avg): &f" + String.format("%.2f", msptTracker.getAverageMspt())));
                sender.sendMessage(colorize("&7TPS:        &f" + String.format("%.2f", msptTracker.getTps())));
                if (config.msptVarianceEnabled) {
                    sender.sendMessage(colorize("&7MSPT stddev: &f" + String.format("%.2f", msptTracker.getMsptStdDev())
                            + " &7(threshold: &f" + String.format("%.1f", config.msptVarianceThreshold) + "&7)"));
                }
                // DEBUG: show raw Paper tick-time samples backing getAverageMspt()
                if (args.length > 1 && args[1].equalsIgnoreCase("debug")) {
                    try {
                        long[] tickTimes = Bukkit.getServer().getTickTimes();
                        sender.sendMessage(colorize("&7Samples: &f" + (tickTimes == null ? 0 : tickTimes.length)
                                + " &7(source: Paper getTickTimes)"));
                        if (tickTimes != null && tickTimes.length > 0) {
                            double min = Double.MAX_VALUE, max = 0;
                            for (long t : tickTimes) {
                                double ms = t / 1_000_000.0;
                                min = Math.min(min, ms);
                                max = Math.max(max, ms);
                            }
                            sender.sendMessage(colorize("&7Min: &f" + String.format("%.2f", min)
                                    + " &7Max: &f" + String.format("%.2f", max)));
                            StringBuilder last = new StringBuilder();
                            int from = Math.max(0, tickTimes.length - 10);
                            for (int i = from; i < tickTimes.length; i++) {
                                last.append(String.format("%.1f", tickTimes[i] / 1_000_000.0)).append(" ");
                            }
                            sender.sendMessage(colorize("&7Last 10: &f" + last));
                        }
                    } catch (Throwable t) {
                        sender.sendMessage(colorize("&cgetTickTimes() unavailable on this server jar: " + t.getMessage()));
                    }
                }
            }
            case "update" -> {
                if (!requirePermission(sender, "viewdistancetweaks.vdt.command.reload")) return true;
                sender.sendMessage(colorize("&7Running update check..."));
                Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
                    updateChecker.checkForUpdates();
                    Bukkit.getScheduler().runTask(plugin, () -> {
                        String latestVersion = updateChecker.getLatestVersion();
                        if (latestVersion == null) {
                            sender.sendMessage(colorize("&cUpdate check failed."));
                        } else if (latestVersion.equals(plugin.getDescription().getVersion())) {
                            sender.sendMessage(colorize("&aPlugin is up to date (" + latestVersion + ")."));
                        } else {
                            sender.sendMessage(colorize("&eUpdate available: &f" + latestVersion));
                            sender.sendMessage(colorize("&7modrinth.com/project/" + ViewDistanceTweaks.MODRINTH_PROJECT_ID));
                        }
                    });
                });
            }
            case "preset" -> {
                if (!requirePermission(sender, "viewdistancetweaks.vdt.command.preset")) return true;
                if (args.length < 2) {
                    sender.sendMessage(colorize("&cUsage: /vdt preset <" + String.join("|", ConfigPresets.PRESETS.keySet()) + ">"));
                    return true;
                }
                Map<String, Object> preset = ConfigPresets.PRESETS.get(args[1].toLowerCase());
                if (preset == null) {
                    sender.sendMessage(colorize("&cUnknown preset: " + args[1]
                            + " &7(available: " + String.join(", ", ConfigPresets.PRESETS.keySet()) + ")"));
                    return true;
                }
                config.applyPreset(plugin.getConfig(), preset);
                plugin.saveConfig();
                plugin.reloadConfiguration();
                if (config.pluginEnabled) engine.armSchedule();
                sender.sendMessage(colorize("&aApplied preset &f" + args[1].toLowerCase() + "&a ("
                        + preset.size() + " values changed). Config reloaded — fine-tune further as needed."));
            }
            default -> sendHelp(sender);
        }
        return true;
    }

    private boolean requirePermission(CommandSender sender, String permission) {
        if (sender.hasPermission(permission)) return true;
        sender.sendMessage(colorize("&cNo permission."));
        return false;
    }

    private void applyOverride(CommandSender sender, String worldName,
                               int simDist, int viewDist, int durationMinutes, String label) {
        List<World> targets = new ArrayList<>();
        if (worldName != null) {
            World w = Bukkit.getWorld(worldName);
            if (w == null) { sender.sendMessage(colorize("&cWorld not found: " + worldName)); return; }
            targets.add(w);
        } else {
            targets.addAll(Bukkit.getWorlds());
        }

        for (World w : targets) {
            int s = simDist  >= 0 ? simDist  : w.getSimulationDistance();
            int v = viewDist >= 0 ? viewDist : w.getViewDistance();
            if (v < s) {
                // FIX: silently clamping here was confusing — an admin running
                // /vdt viewdistance 5 while sim is 8 would see nothing happen and no explanation.
                sender.sendMessage(colorize("&e" + w.getName() + ": requested view distance " + v
                        + " is below simulation distance " + s + " — using " + s + " instead (view must be >= sim)."));
                v = s;
            }

            if (durationMinutes > 0) {
                long expiry = engine.getTickCounter() + (long) durationMinutes * 60 * 20;
                engine.setTemporaryOverride(w.getName(), s, v, expiry);
            } else {
                // FIX: this used to call clearTemporaryOverride() and just apply the value once,
                // so the automatic engine would silently start drifting away from it on the very
                // next check cycle - despite the message below claiming it's "permanent until
                // reload". Register it as a non-expiring override instead, so checkWorld() keeps
                // re-applying it every cycle until /vdt reload actually clears it.
                engine.setTemporaryOverride(w.getName(), s, v, Long.MAX_VALUE);
            }
            engine.applyDistances(w, s, v, true);
        }
        String dur = durationMinutes > 0 ? " for " + durationMinutes + " min." : " (permanent until reload)";
        sender.sendMessage(colorize("&a" + label + " set" + dur + "."));
    }

    private void sendHelp(CommandSender s) {
        s.sendMessage(colorize("&6--- VDT Commands ---"));
        s.sendMessage(colorize("&e/vdt reload                              &7- Reload configuration"));
        s.sendMessage(colorize("&e/vdt status [--weight]                   &7- Show status"));
        s.sendMessage(colorize("&e/vdt simulate [world]                    &7- Preview next check without applying it"));
        s.sendMessage(colorize("&e/vdt simulationdistance <value> [world] [--duration <min>]"));
        s.sendMessage(colorize("&e/vdt viewdistance <value> [world] [--duration <min>]"));
        s.sendMessage(colorize("&e/vdt enable / disable                    &7- Toggle the plugin"));
        s.sendMessage(colorize("&e/vdt mspt                                &7- Show MSPT, TPS & variance"));
        s.sendMessage(colorize("&e/vdt preset <" + String.join("|", ConfigPresets.PRESETS.keySet()) + ">"));
        s.sendMessage(colorize("&e/vdt update                              &7- Check for updates"));
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 1)
            return filterStart(args[0], "reload","status","simulate","simulationdistance","viewdistance","enable","disable","mspt","preset","update");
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
            return filterStart(args[1], "--weight");
        if (args.length == 2 && args[0].equalsIgnoreCase("simulate")) {
            List<String> worlds = new ArrayList<>();
            Bukkit.getWorlds().forEach(w -> worlds.add(w.getName()));
            return filterStart(args[1], worlds.toArray(new String[0]));
        }
        return Collections.emptyList();
    }

    // -------------------------------------------------------------------------
    // Helper methods
    // -------------------------------------------------------------------------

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
}
