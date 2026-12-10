package dev.paperstream.viewdistancetweaks.config;

import static dev.paperstream.viewdistancetweaks.util.TextUtil.colorize;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.logging.Logger;

/** Loads messages.yml and resolves message keys with {placeholder} substitution. */
public final class Messages {

    private static final Map<String, String> DEFAULTS = new LinkedHashMap<>();

    static {
        // --- generic ---
        DEFAULTS.put("prefix", "");
        DEFAULTS.put("no-permission", "&cNo permission.");
        DEFAULTS.put("world-not-found", "&cWorld not found: {world}");
        DEFAULTS.put("invalid-value", "&cInvalid value (minimum {min}).");
        DEFAULTS.put("invalid-range", "&cInvalid value: &f{value}&c. Must be between &f{min}&c and &f{max}&c.");

        // --- reload / enable / disable ---
        DEFAULTS.put("reloaded", "&aConfiguration reloaded.");
        DEFAULTS.put("enabled", "&aPlugin enabled.");
        DEFAULTS.put("disabled", "&cPlugin disabled.");

        // --- status ---
        DEFAULTS.put("status.header", "&6=== ViewDistanceTweaks Status ===");
        DEFAULTS.put("status.summary", "&7Mode: &f{mode} &7| MSPT: &f{mspt} &7| TPS: &f{tps} &7| Active: &f{active}");
        DEFAULTS.put("status.variance", "&7MSPT variance (stddev): {color}{stddev}ms &7(threshold: &f{threshold}ms&7){warning}");
        DEFAULTS.put("status.variance-unstable", " &c⚠ unstable");
        DEFAULTS.put("status.variance-no-samples", "&7MSPT variance: &8not enough samples yet");
        DEFAULTS.put("status.grace", "&e⏳ Startup grace active: &f{seconds}s remaining &7(sim={sim}, view={view})");
        DEFAULTS.put("status.update", "&eUpdate available: &f{version} &e→ modrinth.com/project/{project}");
        DEFAULTS.put("status.world", "&e{world} &7| Sim: &f{sim} &7| View: &f{view} &7| Ticking: &f{ticking} &7| Non-Ticking: &f{nonticking}");
        DEFAULTS.put("status.world-weight", " &7| Weight: &f{weight}");
        DEFAULTS.put("status.world-next-check", " &7| Next check: &f{seconds}s");
        DEFAULTS.put("status.world-next-check-override", " &8(override: {interval}t)");

        // --- status --fixed ---
        DEFAULTS.put("status.fixed.header", "&6=== Active per-player overrides ===");
        DEFAULTS.put("status.fixed.none", "&7No player currently has a fixed view or simulation distance.");
        DEFAULTS.put("status.fixed.disabled", "&7No per-player distance feature is enabled in config.yml &8(per-player-fixed-view-distance, per-player-fixed-simulation-distance, afk-player-throttling, ping-throttling).");
        DEFAULTS.put("status.fixed.entry", "&e{player} &7in &f{world}");
        DEFAULTS.put("status.fixed.view", "  &7View: &a{value} &8(world: {worldValue}) {source}");
        DEFAULTS.put("status.fixed.sim", "  &7Sim:  &a{value} &8(world: {worldValue}) {source}");
        DEFAULTS.put("status.fixed.source-afk", "&6[AFK]");
        DEFAULTS.put("status.fixed.source-ping", "&b[PING]");
        DEFAULTS.put("status.fixed.source-region", "&c[REGION]");
        DEFAULTS.put("status.fixed.source-permission", "&8[permission]");
        DEFAULTS.put("status.fixed.hint", "&8Grant &7{viewPrefix}<2-32> &8or &7{simPrefix}<2-32>&8; highest value wins.");

        // --- history ---
        DEFAULTS.put("history.header", "&6=== Last {count} distance changes ===");
        DEFAULTS.put("history.empty", "&7No distance changes recorded yet since the last restart.");
        DEFAULTS.put("history.entry", "&8{ago} &e{world} &7Sim: &f{oldSim}&7→&a{newSim} &7View: &f{oldView}&7→&a{newView}");
        DEFAULTS.put("history.reason", "  &8{reason}");

        // --- simulate ---
        DEFAULTS.put("simulate.disabled", "&cPlugin is disabled - enable it first (/vdt enable) to simulate a check.");
        DEFAULTS.put("simulate.header", "&6=== /vdt simulate {world} ===");
        DEFAULTS.put("simulate.note", "&7This shows what the NEXT check would compute. Nothing is applied.");
        DEFAULTS.put("simulate.mspt", "&7Current MSPT: &f{mspt} &7| stddev: &f{stddev}");
        DEFAULTS.put("simulate.empty", "&7Nothing to simulate (no worlds matched).");
        DEFAULTS.put("simulate.entry", "&e{world} &7| Sim: &f{currentSim} {arrow} {color}{targetSim} &7| View: &f{currentView} {arrow} {color}{targetView}");
        DEFAULTS.put("simulate.reason", "  &8{reason}{verdict}");
        DEFAULTS.put("simulate.would-apply", " &a[would apply]");
        DEFAULTS.put("simulate.would-not-apply", " &8[not yet / no change]");

        // --- overrides ---
        DEFAULTS.put("override.usage-sim", "&cUsage: /vdt simulationdistance <value> [world] [--duration <min>]");
        DEFAULTS.put("override.usage-view", "&cUsage: /vdt viewdistance <value> [world] [--duration <min>]");
        DEFAULTS.put("override.view-below-sim", "&e{world}: requested view distance {view} is below simulation distance {sim} - using {sim} instead (view must be >= sim).");
        DEFAULTS.put("override.applied-temporary", "&a{label} set for {minutes} min.");
        DEFAULTS.put("override.applied-permanent", "&a{label} set (permanent until reload).");
        DEFAULTS.put("override.label-sim", "Simulation distance");
        DEFAULTS.put("override.label-view", "View distance");

        // --- mspt ---
        DEFAULTS.put("mspt.avg", "&7MSPT (avg): &f{mspt}");
        DEFAULTS.put("mspt.tps", "&7TPS:        &f{tps}");
        DEFAULTS.put("mspt.stddev", "&7MSPT stddev: &f{stddev} &7(threshold: &f{threshold}&7)");
        DEFAULTS.put("mspt.samples", "&7Samples: &f{count} &7(source: Paper getTickTimes)");
        DEFAULTS.put("mspt.minmax", "&7Min: &f{min} &7Max: &f{max}");
        DEFAULTS.put("mspt.last10", "&7Last 10: &f{values}");
        DEFAULTS.put("mspt.unavailable", "&cgetTickTimes() unavailable on this server jar: {error}");
        DEFAULTS.put("analyze.header", "&6--- Config analysis --- &7(suggestions only, nothing is changed)");
        DEFAULTS.put("analyze.problem", "&c! &f{option} &7- &f{suggestion}");
        DEFAULTS.put("analyze.suggestion", "&e~ &f{option} &7- &f{suggestion}");
        DEFAULTS.put("analyze.fine", "&a+ &f{suggestion}");
        DEFAULTS.put("analyze.problem-general", "&c! &f{suggestion}");
        DEFAULTS.put("analyze.suggestion-general", "&e~ &f{suggestion}");
        DEFAULTS.put("analyze.because", "&8    {because}");
        DEFAULTS.put("analyze.footer", "&7Apply anything you agree with in config.yml, then &f/vdt reload&7.");
        DEFAULTS.put("doctor.header", "&6--- ViewDistanceTweaks doctor --- &7(reads only, changes nothing)");
        DEFAULTS.put("doctor.ok", "&a+ &f{text}");
        DEFAULTS.put("doctor.warn", "&e~ &f{text}");
        DEFAULTS.put("doctor.problem", "&c! &f{text}");
        DEFAULTS.put("doctor.footer-ok", "&aNo problems found. Paste this output into a bug report if something still looks wrong.");
        DEFAULTS.put("doctor.footer-problems", "&c{count} problem(s) found. Fix them in config.yml, then &f/vdt reload&c.");
        DEFAULTS.put("mspt.perworld.header", "&7Per-world MSPT &8(&f{source}&8)&7:");
        DEFAULTS.put("mspt.perworld.entry", "&7  {world}: &f{mspt}ms &7({share}% of tick){flags}");
        DEFAULTS.put("mspt.perworld.judged", "&7    judged at &f{effective}ms &7(x{factor} of server-wide)");
        DEFAULTS.put("mspt.perworld.state", "&7Per-world MSPT: &f{state}");
        DEFAULTS.put("mspt.perworld.estimated", " &8(estimated)");
        DEFAULTS.put("mspt.perworld.over", " &c(over budget)");

        // --- update checker ---
        DEFAULTS.put("update.checking", "&7Running update check...");
        DEFAULTS.put("update.failed", "&cUpdate check failed.");
        DEFAULTS.put("update.up-to-date", "&aPlugin is up to date ({version}).");
        DEFAULTS.put("update.ahead", "&aYou are running &f{version}&a, which is newer than the latest accepted version (&f{latest}&a). &7Nothing will be offered until a version in your accepted-release-types passes it.");
        DEFAULTS.put("update.available", "&eUpdate available: &f{version}");
        DEFAULTS.put("update.link", "&7modrinth.com/project/{project}");
        DEFAULTS.put("update.downloading", "&7Downloading {version}...");
        DEFAULTS.put("update.staged", "&aDownloaded {version}. &7It will be installed on the next server restart.");
        DEFAULTS.put("update.already-staged", "&a{version} is already waiting in the update folder. &7Restart to apply it.");
        DEFAULTS.put("update.download-failed", "&cDownload failed: &7{reason}");
        // --- pre-generation ---
        DEFAULTS.put("pregen.auto-disabled", "&7Note: automatic pre-generation is off, so this run will not restart by itself. &8(idle-pregeneration.enabled in config.yml)");
        DEFAULTS.put("pregen.usage-start", "&cUsage: &f/vdt pregen start <world> [radius] [--here]");
        DEFAULTS.put("pregen.start-failed", "&cCould not start: &7{reason}");
        DEFAULTS.put("pregen.started", "&aPre-generation started for &f{world}&a: radius {radius} chunks (~{blocks} blocks), &f{chunks}&a chunks total.");
        DEFAULTS.put("pregen.border-clamped", "&eNote: the world border only leaves room for &f{actual}&e chunks - starting there instead of the requested {requested}.");
        DEFAULTS.put("pregen.large-warning", "&e⚠ That is {chunks} chunks - expect this to run for many hours. &7/vdt pregen stop keeps the progress, /vdt pregen cancel --confirm discards it.");
        DEFAULTS.put("pregen.already-running", "&7That run is already going. &8Use /vdt pregen status to see it.");
        DEFAULTS.put("pregen.not-running", "&7No pre-generation run is active.");
        DEFAULTS.put("pregen.paused", "&ePre-generation paused. &7Progress is kept.");
        DEFAULTS.put("pregen.resumed", "&aPre-generation resumed.");
        DEFAULTS.put("pregen.stopped", "&ePre-generation stopped. &7Progress kept - use &f/vdt pregen resume&7 to continue.");
        DEFAULTS.put("pregen.cancel-confirm", "&cThis discards {processed}/{total} chunks of progress. &7Run &f/vdt pregen cancel --confirm&7 if you are sure.");
        DEFAULTS.put("pregen.cancelled", "&cPre-generation cancelled and progress deleted.");
        DEFAULTS.put("pregen.status-header", "&6=== Pre-generation ===");
        DEFAULTS.put("pregen.status-world", "&7World: &f{world} &7| Radius: &f{radius} &7chunks around &f{centerX},{centerZ}");
        DEFAULTS.put("pregen.status-progress", "&7Progress: &f{processed}&7/&f{total} &7(&a{percent}%&7) &8| generated {generated}, already existed {existing}");
        DEFAULTS.put("pregen.status-rate", "&7Rate: &f{generating} &7generating &8| &f{skipping} &7skipping existing &7| ETA: &f{eta}");
        DEFAULTS.put("pregen.status-paused", "&e⏸ Paused: &7{reason}");
        DEFAULTS.put("pregen.eta-unknown", "not known yet (still crossing existing terrain)");
        DEFAULTS.put("pregen.usage-schedule", "&cUsage: &f/vdt pregen schedule <world> <radius> <HH:mm>&7, or &f/vdt pregen schedule cancel");
        DEFAULTS.put("pregen.schedule-set", "&aScheduled: &f{world}&a, radius {radius} chunks, daily at &f{time}&a server time &7(next run in {eta})&a.");
        DEFAULTS.put("pregen.schedule-cancelled", "&ePre-generation schedule cancelled.");
        DEFAULTS.put("pregen.schedule-none", "&7No pre-generation run is scheduled.");
        DEFAULTS.put("pregen.schedule-status", "&7Scheduled: &f{world}&7, radius {radius} chunks &8| next run in &f{eta}");
        DEFAULTS.put("help.pregen", "&e/vdt pregen <start|pause|resume|stop|cancel|schedule|status>  &7- Pre-generate terrain");

        DEFAULTS.put("update.auto-disabled", "&7Auto-update is off. Enable auto-update.enabled in config.yml, or run &f/vdt update download&7.");

        // --- presets ---
        DEFAULTS.put("preset.usage", "&cUsage: /vdt preset <{presets}>");
        DEFAULTS.put("preset.unknown", "&cUnknown preset: {preset} &7(available: {presets})");
        DEFAULTS.put("preset.applied", "&aApplied preset &f{preset}&a ({count} values changed). Config reloaded - fine-tune further as needed.");

        // --- 2.7 subsystems ---
        DEFAULTS.put("status.profile", "&7Active profile: &b{profile}");
        DEFAULTS.put("status.memory", "&7Free heap: {color}{free}% &7(min {threshold}% | {used}MB live / {max}MB){warning}");
        DEFAULTS.put("status.memory-blocking", " &c⚠ increases blocked");
        DEFAULTS.put("status.afk", "&7AFK players throttled: &f{count} &8(via {source})");
        DEFAULTS.put("status.ping", "&7High-ping players throttled: &f{count} &8(threshold {threshold}ms)");
        DEFAULTS.put("status.relief", "&c⚠ Emergency relief active in: &f{worlds}");
        DEFAULTS.put("status.world-complexity", " &7| Complexity: &f{multiplier}");
        DEFAULTS.put("status.world-chunkgen", " &7| Chunk gen: {color}{rate}/s");
        DEFAULTS.put("status.world-contested", " &c| not managed: overwritten by something else");
        DEFAULTS.put("status.world-client-view", " &7| Client max: &f{client}");
        DEFAULTS.put("status.world-cluster", " &7| Cluster bonus: &a+{bonus}");

        DEFAULTS.put("profile.current", "&7Active profile: &b{profile}");
        DEFAULTS.put("profile.available", "&7Available: &f{profiles}");
        DEFAULTS.put("profile.unknown", "&cUnknown profile: {profile} &7(available: {profiles})");
        DEFAULTS.put("profile.applied", "&aSwitched to profile &f{profile}&a.");
        DEFAULTS.put("help.profile", "&e/vdt profile [name]                      &7- Show or switch the active profile");
        DEFAULTS.put("help.analyze", "&e/vdt analyze                             &7- Suggestions from this server's own history");
        DEFAULTS.put("diagnose.active", "&aDiagnostics are recording to &f{folder}&a, one file per day. &7/vdt diagnose off stops it.");
        DEFAULTS.put("diagnose.inactive", "&7Diagnostics are off. &f/vdt diagnose on &7starts recording to &f{folder}&7.");
        DEFAULTS.put("diagnose.status", "&7Today: &f{file} &7({size} KB, {entries} entries since start), a sample every &f{interval}s&7.");
        DEFAULTS.put("diagnose.note-saved", "&aNote saved.");
        DEFAULTS.put("diagnose.note-usage", "&cUsage: /vdt diagnose note <text>");
        DEFAULTS.put("diagnose.send-preview", "&7Report from the last 24 hours: &f{lines} entries&7, &f{size} KB&7, &f{worlds} worlds &7(names replaced by world_1, world_2 ...). Not included: player names, IPs, world names, notes, other plugins. Goes to &f{url}&7. Privacy: &f{privacy}");
        DEFAULTS.put("diagnose.send-short", "&eOnly {minutes} min of data so far. A report is more useful after the server has run for a few hours.");
        DEFAULTS.put("diagnose.send-confirm-hint","&eTo send it, run &f/vdt diagnose send confirm &e(valid for 60 seconds).");
        DEFAULTS.put("diagnose.send-nothing", "&cNothing recorded in the last 24 hours. &f/vdt diagnose on &cstarts recording, try again later.");
        DEFAULTS.put("diagnose.send-expired", "&cNothing to confirm. Run &f/vdt diagnose send &cfirst.");
        DEFAULTS.put("diagnose.send-sending", "&7Sending ...");
        DEFAULTS.put("diagnose.send-ok", "&aReport sent. &7View it at &f{url}");
        DEFAULTS.put("diagnose.send-ok-delete", "&7Delete it with &f/vdt diagnose delete {id} &7or on the web with the delete key &f{key}&7.");
        DEFAULTS.put("diagnose.send-failed", "&cReport not sent: {error}");
        DEFAULTS.put("diagnose.delete-usage", "&cUsage: /vdt diagnose delete <id>");
        DEFAULTS.put("diagnose.delete-ok", "&aReport {id} deleted.");
        DEFAULTS.put("diagnose.delete-failed", "&cCould not delete the report: {error}");
        DEFAULTS.put("diagnose.reports-none", "&7No reports sent from this server yet.");
        DEFAULTS.put("diagnose.reports-header", "&6Reports sent from this server:");
        DEFAULTS.put("diagnose.reports-line", "&7{time} &f{id} &7({kind}) &f{url}");
        DEFAULTS.put("help.diagnose", "&e/vdt diagnose [on|off|status|note <text>|send|delete <id>|reports] &7- Record what the plugin sees to a log file and send it anonymised");
        DEFAULTS.put("help.doctor", "&e/vdt doctor                              &7- Check setup, conflicts and updates in one go");

        // --- help ---
        DEFAULTS.put("help.header", "&6--- VDT Commands ---");
        DEFAULTS.put("help.reload", "&e/vdt reload                              &7- Reload configuration");
        DEFAULTS.put("help.status", "&e/vdt status [--weight|--fixed]           &7- Show status");
        DEFAULTS.put("help.simulate", "&e/vdt simulate [world]                    &7- Preview next check without applying it");
        DEFAULTS.put("help.history", "&e/vdt history                             &7- Show recent distance changes");
        DEFAULTS.put("help.simulationdistance", "&e/vdt simulationdistance <value> [world] [--duration <min>]");
        DEFAULTS.put("help.viewdistance", "&e/vdt viewdistance <value> [world] [--duration <min>]");
        DEFAULTS.put("help.toggle", "&e/vdt enable / disable                    &7- Toggle the plugin");
        DEFAULTS.put("help.mspt", "&e/vdt mspt                                &7- Show MSPT, TPS & variance");
        DEFAULTS.put("help.preset", "&e/vdt preset <{presets}>");
        DEFAULTS.put("help.update", "&e/vdt update [download]                   &7- Check for updates, or download one now");
    }

    private final Map<String, String> messages = new LinkedHashMap<>(DEFAULTS);
    private String prefix = "";

    /** (Re)loads messages.yml from the data folder, creating it from the jar on first run. */
    public void load(JavaPlugin plugin) {
        Logger logger = plugin.getLogger();
        File file = new File(plugin.getDataFolder(), "messages.yml");
        if (!file.exists()) {
            plugin.saveResource("messages.yml", false);
        }

        messages.clear();
        messages.putAll(DEFAULTS);

        FileConfiguration cfg = YamlConfiguration.loadConfiguration(file);

        // Also merge the jar's copy as a second-level fallback, so keys the user
        // deleted from their file still resolve to the shipped text rather than
        // to whatever DEFAULTS happens to hold.
        try (InputStream in = plugin.getResource("messages.yml")) {
            if (in != null) {
                cfg.setDefaults(YamlConfiguration.loadConfiguration(
                        new InputStreamReader(in, StandardCharsets.UTF_8)));
            }
        } catch (Exception exc) {
            logger.warning("Could not read the bundled messages.yml: " + exc.getMessage());
        }

        List<String> missing = new ArrayList<>();
        for (String key : DEFAULTS.keySet()) {
            String value = cfg.getString(key);
            if (value == null) {
                missing.add(key);
            } else {
                messages.put(key, value);
            }
        }
        if (!missing.isEmpty()) {
            // This reported a bare count and told the admin to delete the file. The
            // count was right and the advice was not - the shipped messages.yml had itself
            // fallen behind the code defaults from 2.8 onwards, so regenerating handed back
            // the same incomplete copy and threw away any customisation for nothing. Naming
            // the keys mirrors what the config-version check does, and lets someone add the
            // ones they actually want to change by hand.
            logger.info(missing.size() + " message key(s) are missing from messages.yml - the built-in "
                    + "text is used for those: " + String.join(", ", missing));
            logger.info("Add them by hand to customise them, or move messages.yml aside and let it "
                    + "regenerate (this discards your edits).");
        }

        prefix = messages.getOrDefault("prefix", "");
    }

    /**
     * Resolves a key and substitutes {placeholder} pairs, then translates colour codes.
     *
     * @param replacements alternating key/value pairs, e.g. get("status.world", "world", name)
     */
    public String get(String key, Object... replacements) {
        String raw = messages.get(key);
        if (raw == null) raw = DEFAULTS.getOrDefault(key, key);

        // A dangling replacement is a mistake on our side, and every call site is currently
        // correct. But this runs inside command handlers, where throwing would replace an
        // admin's output with a stack trace over a cosmetic slip - so the complete pairs are
        // substituted and the odd one out is ignored. The comment here used to promise
        // exactly that while the code threw.
        int pairs = replacements.length - (replacements.length % 2);
        for (int i = 0; i < pairs; i += 2) {
            raw = raw.replace("{" + replacements[i] + "}", String.valueOf(replacements[i + 1]));
        }
        return colorize(prefix + raw);
    }

    /** Same as {@link #get} but without the configured prefix - for continuation lines. */
    public String getRaw(String key, Object... replacements) {
        String withPrefix = get(key, replacements);
        String colouredPrefix = colorize(prefix);
        return colouredPrefix.isEmpty() || !withPrefix.startsWith(colouredPrefix)
                ? withPrefix
                : withPrefix.substring(colouredPrefix.length());
    }
}
