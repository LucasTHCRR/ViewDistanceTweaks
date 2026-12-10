package dev.paperstream.viewdistancetweaks.report;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/** Merkt sich gesendete Berichte (ID, Link, Loeschschluessel) in plugins/ViewDistanceTweaks/reports.json. */
public final class ReportStore {

    public record Entry(String id, String readUrl, String deleteKey, long time, String kind) {}

    private static final int KEEP = 20;
    private final File file;
    private final Gson gson = new GsonBuilder().setPrettyPrinting().create();

    public ReportStore(File dataFolder) {
        this.file = new File(dataFolder, "reports.json");
    }

    private synchronized JsonObject read() {
        try {
            if (file.isFile()) return JsonParser.parseString(Files.readString(file.toPath(), StandardCharsets.UTF_8)).getAsJsonObject();
        } catch (Exception ignored) {
        }
        return new JsonObject();
    }

    private synchronized void write(JsonObject o) {
        try {
            Files.createDirectories(file.getParentFile().toPath());
            Files.writeString(file.toPath(), gson.toJson(o), StandardCharsets.UTF_8);
        } catch (Exception ignored) {
        }
    }

    public synchronized List<Entry> list() {
        List<Entry> out = new ArrayList<>();
        JsonObject o = read();
        if (!o.has("reports")) return out;
        for (var e : o.getAsJsonArray("reports")) {
            JsonObject r = e.getAsJsonObject();
            out.add(new Entry(r.get("id").getAsString(), r.get("readUrl").getAsString(), r.get("deleteKey").getAsString(),
                    r.get("time").getAsLong(), r.get("kind").getAsString()));
        }
        return out;
    }

    public synchronized void add(Entry e) {
        List<Entry> all = list();
        all.add(0, e);
        JsonObject o = read();
        JsonArray arr = new JsonArray();
        for (int i = 0; i < Math.min(all.size(), KEEP); i++) {
            Entry x = all.get(i);
            JsonObject r = new JsonObject();
            r.addProperty("id", x.id());
            r.addProperty("readUrl", x.readUrl());
            r.addProperty("deleteKey", x.deleteKey());
            r.addProperty("time", x.time());
            r.addProperty("kind", x.kind());
            arr.add(r);
        }
        o.add("reports", arr);
        write(o);
    }

    public synchronized Entry find(String id) {
        for (Entry e : list()) if (e.id().equals(id)) return e;
        return null;
    }

    public synchronized void remove(String id) {
        JsonObject o = read();
        JsonArray arr = new JsonArray();
        for (Entry e : list()) {
            if (e.id().equals(id)) continue;
            JsonObject r = new JsonObject();
            r.addProperty("id", e.id());
            r.addProperty("readUrl", e.readUrl());
            r.addProperty("deleteKey", e.deleteKey());
            r.addProperty("time", e.time());
            r.addProperty("kind", e.kind());
            arr.add(r);
        }
        o.add("reports", arr);
        write(o);
    }

    public synchronized String lastDaily() {
        JsonObject o = read();
        return o.has("lastDaily") ? o.get("lastDaily").getAsString() : "";
    }

    public synchronized void setLastDaily(String date) {
        JsonObject o = read();
        o.addProperty("lastDaily", date);
        write(o);
    }
}
