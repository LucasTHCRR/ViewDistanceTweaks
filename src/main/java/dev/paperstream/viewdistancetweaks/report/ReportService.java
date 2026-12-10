package dev.paperstream.viewdistancetweaks.report;

import com.google.gson.JsonObject;
import dev.paperstream.viewdistancetweaks.config.VdtConfig;
import dev.paperstream.viewdistancetweaks.engine.DiagnosticsLog;
import dev.paperstream.viewdistancetweaks.util.SchedulerAdapter;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.plugin.Plugin;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.zip.GZIPOutputStream;

/** Baut den anonymen Bericht, sendet ihn und loescht ihn wieder. Sendet nie von allein, ausser der taegliche Bericht ist in der Config eingeschaltet. */
public final class ReportService {

    /** Was ein Bericht enthaelt, bevor er gesendet wird. */
    public record Built(byte[] gz, int lines, int worlds, String first, String last) {}

    static final String NOTHING = "nothing recorded in the last 24 hours";

    private final Plugin plugin;
    private final VdtConfig config;
    private final SchedulerAdapter scheduler;
    private final DiagnosticsLog diagnostics;
    private final ReportClient client;
    private final ReportStore store;
    private static final ReportFilter FILTER = new ReportFilter();
    private volatile long nextDailyTry = 0;
    private volatile boolean dailyBusy = false;

    public ReportService(Plugin plugin, VdtConfig config, SchedulerAdapter scheduler, DiagnosticsLog diagnostics) {
        this.plugin = plugin;
        this.config = config;
        this.scheduler = scheduler;
        this.diagnostics = diagnostics;
        this.client = new ReportClient(plugin.getDescription().getVersion());
        this.store = new ReportStore(plugin.getDataFolder());
    }

    public ReportStore store() {
        return store;
    }

    public String privacyUrl() {
        return config.reportUrl + "/privacy";
    }

    /** Umgebungstyp je Welt, auf dem Server-Thread gelesen. */
    private static Map<String, String> worldEnvironments() {
        Map<String, String> env = new HashMap<>();
        for (World w : Bukkit.getWorlds()) {
            env.put(w.getName(), switch (w.getEnvironment()) {
                case NORMAL -> "overworld";
                case NETHER -> "nether";
                case THE_END -> "end";
                default -> "custom";
            });
        }
        return env;
    }

    /** Sammelt die letzten 24 Stunden, schwaerzt sie und packt sie. null, wenn es nichts zu senden gibt. */
    public Built build(Map<String, String> env) {
        List<JsonObject> raw = ReportCollector.collect(diagnostics.folder(), Instant.now().minusSeconds(86400));
        return buildFrom(raw, env);
    }

    static Built buildFrom(List<JsonObject> raw, Map<String, String> env) {
        ReportFilter.WorldMapper mapper = new ReportFilter.WorldMapper(env);
        StringBuilder sb = new StringBuilder();
        int n = 0;
        String first = null, last = null;
        boolean hasSample = false;
        for (JsonObject line : raw) {
            JsonObject clean = FILTER.filterLine(line, mapper);
            if (clean == null) continue;
            String type = clean.get("type").getAsString();
            if (type.equals("sample") || type.equals("spike")) hasSample = true;
            sb.append(clean).append('\n');
            n++;
            String t = clean.get("time").getAsString();
            if (first == null || t.compareTo(first) < 0) first = t;
            if (last == null || t.compareTo(last) > 0) last = t;
        }
        if (n == 0 || !hasSample) return null;
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            try (GZIPOutputStream gz = new GZIPOutputStream(bos)) {
                gz.write(sb.toString().getBytes(StandardCharsets.UTF_8));
            }
            return new Built(bos.toByteArray(), n, mapper.count(), first, last);
        } catch (Exception e) {
            return null;
        }
    }

    /** Vorschau fuer den Befehl, auf dem aufrufenden Thread. */
    public Built preview() {
        return build(worldEnvironments());
    }

    /** Sendet auf einem eigenen Thread. callback kommt von diesem Thread. */
    public void send(String trigger, Consumer<ReportClient.Result> callback) {
        Map<String, String> env = worldEnvironments();
        scheduler.runAsync(() -> {
            Built b = build(env);
            if (b == null) {
                callback.accept(new ReportClient.Result(false, null, null, null, NOTHING));
                return;
            }
            ReportClient.Result r = client.upload(config.reportUrl, b.gz(), trigger);
            if (r.ok()) {
                store.add(new ReportStore.Entry(r.id(), r.readUrl(), r.deleteKey(), System.currentTimeMillis(), trigger));
            }
            callback.accept(r);
        });
    }

    public void delete(String id, Consumer<String> callback) {
        ReportStore.Entry e = store.find(id);
        if (e == null) {
            callback.accept("unknown report id");
            return;
        }
        scheduler.runAsync(() -> {
            String err = client.delete(config.reportUrl, e.id(), e.deleteKey());
            // 404 heisst: serverseitig schon weg (abgelaufen), dann nur lokal aufraeumen
            if (err == null || err.equals("HTTP 404")) {
                store.remove(id);
                callback.accept(null);
            } else {
                callback.accept(err);
            }
        });
    }

    // ---------- taeglicher Bericht ----------

    public static LocalTime parseDailyTime(String s) {
        try {
            return LocalTime.parse(s.length() == 4 ? "0" + s : s);
        } catch (Exception e) {
            return null;
        }
    }

    public static boolean due(LocalTime now, LocalTime at, String lastDaily, LocalDate today) {
        return !now.isBefore(at) && !today.toString().equals(lastDaily);
    }

    /** Wird etwa alle 30 Sekunden aufgerufen. */
    public void tickDaily() {
        if (!config.reportDailyEnabled || dailyBusy) return;
        LocalTime at = parseDailyTime(config.reportDailyTime);
        if (at == null) return;
        if (System.currentTimeMillis() < nextDailyTry) return;
        ZoneId zone = ZoneId.systemDefault();
        LocalDate today = LocalDate.now(zone);
        if (!due(LocalTime.now(zone), at, store.lastDaily(), today)) return;
        dailyBusy = true;
        send("daily", r -> {
            try {
                if (r.ok()) {
                    store.setLastDaily(today.toString());
                    plugin.getLogger().info("Daily report sent. View it at " + r.readUrl() + " (delete with /vdt diagnose delete " + r.id() + ").");
                } else if (NOTHING.equals(r.error())) {
                    store.setLastDaily(today.toString());
                    plugin.getLogger().info("Daily report skipped: nothing was recorded in the last 24 hours. Is diagnostics.enabled on?");
                } else {
                    nextDailyTry = System.currentTimeMillis() + 30 * 60_000L;
                    plugin.getLogger().warning("Daily report could not be sent: " + r.error() + ". Trying again in 30 minutes.");
                }
            } finally {
                dailyBusy = false;
            }
        });
    }
}
