package dev.paperstream.viewdistancetweaks.engine;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.paperstream.viewdistancetweaks.config.VdtConfig;
import dev.paperstream.viewdistancetweaks.config.WorldSettings;
import dev.paperstream.viewdistancetweaks.util.MemoryMonitor;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.plugin.Plugin;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.GZIPOutputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Schreibt Messwerte und Entscheidungen nach plugins/ViewDistanceTweaks/diagnostics, eine JSON-Zeile pro Eintrag. */
public final class DiagnosticsLog {

    private final Plugin plugin;
    private final VdtConfig config;
    private final File folder;

    private ExecutorService writer;
    private boolean active;
    private long nextSampleAt;
    private long nextSpikeSampleAt;
    private final AtomicLong entriesToday = new AtomicLong();
    private volatile boolean sizeLimitReported;
    private volatile LocalDate currentDay;

    public DiagnosticsLog(Plugin plugin, VdtConfig config) {
        this.plugin = plugin;
        this.config = config;
        this.folder = plugin == null ? null : new File(plugin.getDataFolder(), "diagnostics");
    }

    public boolean isActive() {
        return active;
    }

    public File folder() {
        return folder;
    }

    public synchronized void start(String platform) {
        if (active || folder == null) return;
        active = true;
        nextSampleAt = System.nanoTime();
        nextSpikeSampleAt = nextSampleAt;
        sizeLimitReported = false;
        writer = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "ViewDistanceTweaks diagnostics");
            t.setDaemon(true);
            return t;
        });
        writer.execute(this::housekeeping);

        JsonObject start = entry("start");
        start.addProperty("plugin", plugin.getDescription().getVersion());
        start.addProperty("server", Bukkit.getName() + " " + Bukkit.getVersion());
        start.addProperty("minecraft", Bukkit.getMinecraftVersion());
        start.addProperty("platform", platform);
        start.addProperty("cores", Runtime.getRuntime().availableProcessors());
        start.addProperty("java", System.getProperty("java.version"));
        start.addProperty("heapMaxMb", MemoryMonitor.maxMb());
        start.add("config", configSummary());
        write(start);
    }

    public void configReloaded() {
        if (!active) return;
        JsonObject o = entry("config");
        o.add("config", configSummary());
        write(o);
    }

    private JsonObject configSummary() {
        JsonObject cfg = new JsonObject();
        cfg.addProperty("mode", config.adjustmentMode);
        cfg.addProperty("ticksPerCheck", config.ticksPerCheck);
        cfg.addProperty("increaseMspt", config.increaseMsptThreshold);
        cfg.addProperty("decreaseMspt", config.decreaseMsptThreshold);
        cfg.addProperty("tickingTarget", config.globalTickingChunkTarget);
        cfg.addProperty("nonTickingTarget", config.globalNonTickingChunkTarget);
        cfg.addProperty("afk", config.afkThrottleEnabled);
        cfg.addProperty("ping", config.pingThrottleEnabled);
        cfg.addProperty("density", config.densityScalingEnabled);
        cfg.addProperty("perWorldMspt", config.perWorldMsptEnabled);
        cfg.addProperty("chunkGenSafeguard", config.chunkGenSafeguardEnabled);
        cfg.addProperty("chunkGenMinMspt", config.chunkGenMinMspt);
        cfg.addProperty("memorySafeguard", config.memorySafeguardEnabled);
        cfg.addProperty("passedChecksForIncrease", config.passedChecksForIncrease);
        cfg.addProperty("maxIncreaseStep", config.maxIncreaseStep);
        cfg.addProperty("maxDecreaseStep", config.maxDecreaseStep);
        cfg.addProperty("clientViewCap", config.clientViewCapEnabled);
        cfg.addProperty("clientViewCapHeadroom", config.clientViewCapHeadroom);
        cfg.addProperty("profile", config.activeProfile);
        cfg.addProperty("passedChecksForDecrease", config.passedChecksForDecrease);
        cfg.addProperty("startDelay", config.startDelay);
        cfg.addProperty("prioritizeSimulationDistance", config.prioritizeSimulationDistance);
        cfg.addProperty("revertIncreaseIfOverloaded", config.revertIncreaseIfOverloaded);
        cfg.addProperty("msptVariance", config.msptVarianceEnabled);
        cfg.addProperty("msptVarianceThreshold", config.msptVarianceThreshold);
        cfg.addProperty("emptyWorldTarget", config.emptyWorldTarget);
        cfg.addProperty("chunkGenThreshold", config.chunkGenPerSecondThreshold);
        cfg.addProperty("chunkGenLockIncrease", config.chunkGenLockIncrease);
        cfg.addProperty("chunkGenEmergencyView", config.chunkGenEmergencyViewDistance);
        cfg.addProperty("afkMinutes", config.afkTimeMinutes);
        cfg.addProperty("afkSim", config.afkSimDistance);
        cfg.addProperty("afkView", config.afkViewDistance);
        cfg.addProperty("pingMs", config.pingThresholdMs);
        cfg.addProperty("pingSim", config.pingSimDistance);
        cfg.addProperty("pingView", config.pingViewDistance);
        cfg.addProperty("densityRadius", config.densityClusterRadius);
        cfg.addProperty("densityMaxBonus", config.densityMaxBonus);
        cfg.addProperty("memoryMinFreePercent", config.memoryMinFreePercent);
        JsonObject grace = new JsonObject();
        grace.addProperty("enabled", config.startupGraceEnabled);
        grace.addProperty("sim", config.startupGraceSim);
        grace.addProperty("view", config.startupGraceView);
        grace.addProperty("durationTicks", config.startupGraceDurationTicks);
        cfg.add("startupGrace", grace);
        // Grenzen je Welt: ohne sie sieht man nicht, warum eine Welt bei 10/14 stehen bleibt
        JsonArray limits = new JsonArray();
        for (World w : Bukkit.getWorlds()) {
            WorldSettings ws = config.getSettings(w.getName());
            JsonObject o = new JsonObject();
            o.addProperty("name", w.getName());
            o.addProperty("minSim", ws.minSimDistance);
            o.addProperty("maxSim", ws.maxSimDistance);
            o.addProperty("minView", ws.minViewDistance);
            o.addProperty("maxView", ws.maxViewDistance);
            o.addProperty("chunkWeight", ws.chunkWeight);
            o.addProperty("priority", ws.priorityWorld);
            o.addProperty("neverReduceBelowPlayers", ws.neverReduceBelowPlayers);
            o.addProperty("excludeSim", ws.excludeSimulation);
            o.addProperty("excludeView", ws.excludeView);
            limits.add(o);
        }
        cfg.add("worldLimits", limits);
        JsonObject diag = new JsonObject();
        diag.addProperty("intervalSeconds", config.diagnosticsIntervalSeconds);
        diag.addProperty("extraSampleAboveMspt", config.diagnosticsSpikeMspt);
        diag.addProperty("perWorld", config.diagnosticsPerWorld);
        JsonArray only = new JsonArray();
        config.diagnosticsWorlds.forEach(only::add);
        diag.add("worlds", only);
        cfg.add("diagnostics", diag);
        return cfg;
    }

    public synchronized void stop() {
        if (!active) return;
        write(entry("stop"));
        active = false;
        writer.shutdown();
        writer = null;
    }

    public void tick(DistanceEngine engine, MsptTracker mspt) {
        // Nach Uhrzeit statt nach Ticks, sonst wird das Intervall genau dann länger, wenn der Server laggt.
        if (!active || !config.diagnosticsSamples) return;
        long now = System.nanoTime();
        String kind;
        if (now - nextSampleAt >= 0) {
            kind = "sample";
        } else if (config.diagnosticsSpikeMspt > 0 && now - nextSpikeSampleAt >= 0
                && mspt.getAverageMspt() > config.diagnosticsSpikeMspt) {
            // Zusätzlicher Messwert bei Lag, höchstens alle 10 Sekunden.
            kind = "spike";
        } else {
            return;
        }
        nextSpikeSampleAt = now + 10_000_000_000L;
        if (kind.equals("sample")) nextSampleAt = now + Math.max(config.diagnosticsIntervalSeconds, 10) * 1_000_000_000L;

        JsonObject s = entry(kind);
        s.addProperty("players", Bukkit.getOnlinePlayers().size());
        s.addProperty("mspt", round(mspt.getAverageMspt()));
        s.addProperty("tps", round(mspt.getTps()));
        if (mspt.hasEnoughVarianceSamples()) s.addProperty("stddev", round(mspt.getMsptStdDev()));
        int regions = mspt.freshRegionReadings();
        if (regions > 0) {
            JsonArray regionMspt = new JsonArray();
            mspt.freshRegionMspt().forEach(v -> regionMspt.add(round(v)));
            s.add("regionMspt", regionMspt);
        }
        s.addProperty("pluginEnabled", config.pluginEnabled);
        s.addProperty("heapFreePct", round(engine.getFreeMemoryPercent()));
        s.addProperty("heapUsedMb", MemoryMonitor.usedMb());
        s.addProperty("memoryBlocking", engine.isMemoryBlocking());
        if (config.afkThrottleEnabled) s.addProperty("afk", engine.playerSnapshot().countAfk());
        if (config.pingThrottleEnabled) s.addProperty("pingThrottled", engine.playerSnapshot().countPingThrottled());
        JsonArray relief = new JsonArray();
        engine.emergencyRelief().activeWorlds().forEach(relief::add);
        if (!relief.isEmpty()) s.add("relief", relief);

        if (!config.diagnosticsPerWorld) {
            write(s);
            return;
        }
        JsonArray worlds = new JsonArray();
        for (World w : Bukkit.getWorlds()) {
            if (!config.diagnosticsWorlds.isEmpty() && !config.diagnosticsWorlds.contains(w.getName())) continue;
            WorldSettings ws = config.getSettings(w.getName());
            int[] chunks = engine.countChunks(w, ws);
            JsonObject o = new JsonObject();
            o.addProperty("name", w.getName());
            o.addProperty("sim", w.getSimulationDistance());
            o.addProperty("view", w.getViewDistance());
            o.addProperty("players", engine.playerSnapshot().countIn(w.getName()));
            if (config.clientViewCapEnabled) {
                o.addProperty("clientViewMax", engine.playerSnapshot().maxClientViewDistance(w.getName()));
            }
            o.addProperty("ticking", chunks[0]);
            o.addProperty("nonTicking", chunks[1]);
            if (config.chunkGenSafeguardEnabled) {
                o.addProperty("genRate", engine.chunkGenTracker().getRate(w.getName()));
                o.addProperty("generating", engine.chunkGenTracker().isGenerating(w.getName()));
            }
            if (config.densityScalingEnabled) o.addProperty("clusterBonus", engine.clusterBonusFor(w));
            worlds.add(o);
        }
        s.add("worlds", worlds);
        write(s);
    }

    public void change(DistanceEngine.HistoryEntry e) {
        if (!active || !config.diagnosticsChanges) return;
        if (!config.diagnosticsWorlds.isEmpty() && !config.diagnosticsWorlds.contains(e.world())) return;
        JsonObject c = entry("change");
        c.addProperty("world", e.world());
        c.addProperty("oldSim", e.oldSim());
        c.addProperty("newSim", e.newSim());
        c.addProperty("oldView", e.oldView());
        c.addProperty("newView", e.newView());
        c.addProperty("reason", e.reason());
        write(c);
    }

    /** Eigene Notiz, z.B. "Spieler melden Lag am Spawn". Wird immer geschrieben, solange die Aufzeichnung läuft. */
    public boolean note(String text) {
        if (!active) return false;
        JsonObject n = entry("note");
        n.addProperty("text", text.length() > 500 ? text.substring(0, 500) : text);
        write(n);
        return true;
    }

    public File todayFile() {
        return new File(folder, LocalDate.now(ZoneId.systemDefault()) + ".jsonl");
    }

    public long entriesToday() {
        return entriesToday.get();
    }

    private static JsonObject entry(String type) {
        JsonObject o = new JsonObject();
        o.addProperty("time", Instant.now().toString());
        o.addProperty("type", type);
        return o;
    }

    private static double round(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private synchronized void write(JsonObject o) {
        if (writer == null) return;
        String line = o + "\n";
        boolean always = !o.get("type").getAsString().equals("sample") && !o.get("type").getAsString().equals("spike");
        writer.execute(() -> {
            try {
                LocalDate today = LocalDate.now(ZoneId.systemDefault());
                if (!today.equals(currentDay)) {
                    if (currentDay != null) housekeeping();
                    currentDay = today;
                    entriesToday.set(0);
                    sizeLimitReported = false;
                }
                Files.createDirectories(folder.toPath());
                File file = new File(folder, today + ".jsonl");
                if (!always && file.length() > config.diagnosticsMaxFileMb * 1024L * 1024L) {
                    if (!sizeLimitReported) {
                        sizeLimitReported = true;
                        plugin.getLogger().warning("Diagnostics file for today reached diagnostics.max-file-size-mb ("
                                + config.diagnosticsMaxFileMb + " MB); samples pause until tomorrow, changes and notes are still written.");
                    }
                    return;
                }
                Files.writeString(file.toPath(), line, StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                entriesToday.incrementAndGet();
            } catch (IOException e) {
                plugin.getLogger().warning("Could not write diagnostics: " + e.getMessage());
            }
        });
    }

    private void housekeeping() {
        File[] files = folder.listFiles((dir, name) -> name.endsWith(".jsonl") || name.endsWith(".jsonl.gz"));
        if (files == null) return;
        LocalDate today = LocalDate.now(ZoneId.systemDefault());
        LocalDate oldest = today.minusDays(Math.max(config.diagnosticsKeepDays, 1));
        for (File f : files) {
            try {
                LocalDate day = LocalDate.parse(f.getName().substring(0, 10));
                if (day.isBefore(oldest)) {
                    Files.deleteIfExists(f.toPath());
                } else if (config.diagnosticsCompressOld && day.isBefore(today) && f.getName().endsWith(".jsonl")) {
                    File gz = new File(folder, f.getName() + ".gz");
                    try (var in = Files.newInputStream(f.toPath());
                         var out = new GZIPOutputStream(Files.newOutputStream(gz.toPath()))) {
                        in.transferTo(out);
                    }
                    Files.delete(f.toPath());
                }
            } catch (Exception ignored) {
            }
        }
    }
}
