package de.empireblocks.viewDistanceTweaks.engine;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import de.empireblocks.viewDistanceTweaks.config.VdtConfig;
import de.empireblocks.viewDistanceTweaks.config.WorldSettings;
import de.empireblocks.viewDistanceTweaks.util.MemoryMonitor;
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
        writer = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "ViewDistanceTweaks diagnostics");
            t.setDaemon(true);
            return t;
        });
        writer.execute(this::deleteOldFiles);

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
        cfg.addProperty("memorySafeguard", config.memorySafeguardEnabled);
        cfg.addProperty("passedChecksForIncrease", config.passedChecksForIncrease);
        cfg.addProperty("maxIncreaseStep", config.maxIncreaseStep);
        cfg.addProperty("maxDecreaseStep", config.maxDecreaseStep);
        cfg.addProperty("clientViewCap", config.clientViewCapEnabled);
        cfg.addProperty("clientViewCapHeadroom", config.clientViewCapHeadroom);
        cfg.addProperty("profile", config.activeProfile);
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
        long now = System.nanoTime();
        if (!active || now - nextSampleAt < 0) return;
        nextSampleAt = now + Math.max(config.diagnosticsIntervalSeconds, 10) * 1_000_000_000L;

        JsonObject s = entry("sample");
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

        JsonArray worlds = new JsonArray();
        for (World w : Bukkit.getWorlds()) {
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
        if (!active) return;
        JsonObject c = entry("change");
        c.addProperty("world", e.world());
        c.addProperty("oldSim", e.oldSim());
        c.addProperty("newSim", e.newSim());
        c.addProperty("oldView", e.oldView());
        c.addProperty("newView", e.newView());
        c.addProperty("reason", e.reason());
        write(c);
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
        writer.execute(() -> {
            try {
                Files.createDirectories(folder.toPath());
                File file = new File(folder, LocalDate.now(ZoneId.systemDefault()) + ".jsonl");
                Files.writeString(file.toPath(), line, StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (IOException e) {
                plugin.getLogger().warning("Could not write diagnostics: " + e.getMessage());
            }
        });
    }

    private void deleteOldFiles() {
        File[] files = folder.listFiles((dir, name) -> name.endsWith(".jsonl"));
        if (files == null) return;
        LocalDate oldest = LocalDate.now(ZoneId.systemDefault()).minusDays(Math.max(config.diagnosticsKeepDays, 1));
        for (File f : files) {
            try {
                if (LocalDate.parse(f.getName().replace(".jsonl", "")).isBefore(oldest)) Files.deleteIfExists(f.toPath());
            } catch (Exception ignored) {
            }
        }
    }
}
