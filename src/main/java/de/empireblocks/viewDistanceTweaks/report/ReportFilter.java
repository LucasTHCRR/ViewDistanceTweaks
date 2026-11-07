package de.empireblocks.viewDistanceTweaks.report;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** Macht aus Diagnosezeilen einen anonymen Bericht: nur Felder aus dem Schema, Weltnamen ersetzt, Muster fuer IP, UUID und Mail entfernt. */
public final class ReportFilter {

    private static final Pattern TIME = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d{1,9})?Z$");
    private static final Pattern VERSION = Pattern.compile("^[0-9A-Za-z][0-9A-Za-z.+_\\-]{0,39}$");
    private static final Pattern BAD_CHARS = Pattern.compile("[^A-Za-z0-9 ()+.,:=%/_\\-]");
    private static final Pattern IPV4 = Pattern.compile("\\b\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\b");
    private static final Pattern IPV6 = Pattern.compile("(?i)\\b(?:[0-9a-f]{1,4}:){3,7}[0-9a-f]{1,4}\\b");
    private static final Pattern UUID = Pattern.compile("(?i)\\b[0-9a-f]{8}-?[0-9a-f]{4}-?[0-9a-f]{4}-?[0-9a-f]{4}-?[0-9a-f]{12}\\b");
    private static final Pattern MAIL = Pattern.compile("[^\\s@]+@[^\\s@]+\\.[^\\s@]+");

    private final JsonObject schema;

    /** Ordnet echte Weltnamen den Namen world_1, world_2 ... zu, in der Reihenfolge des ersten Auftretens. */
    public static final class WorldMapper {
        private final Map<String, String> names = new LinkedHashMap<>();
        private final Map<String, String> env;

        public WorldMapper(Map<String, String> envByRealName) {
            this.env = envByRealName;
        }

        public String map(String real) {
            return names.computeIfAbsent(real, k -> "world_" + (names.size() + 1));
        }

        public String envOf(String real) {
            return env.getOrDefault(real, "custom");
        }

        /** Echte Namen, laengste zuerst, damit "world_nether" vor "world" ersetzt wird. */
        List<String> known() {
            List<String> all = new ArrayList<>(env.keySet());
            for (String n : names.keySet()) if (!all.contains(n)) all.add(n);
            all.sort(Comparator.comparingInt(String::length).reversed());
            return all;
        }

        public int count() {
            return names.size();
        }
    }

    public ReportFilter() {
        try (InputStream in = ReportFilter.class.getResourceAsStream("/report-schema.json")) {
            this.schema = JsonParser.parseReader(new InputStreamReader(in, StandardCharsets.UTF_8)).getAsJsonObject();
        } catch (Exception e) {
            throw new IllegalStateException("report-schema.json missing", e);
        }
    }

    public int format() {
        return schema.get("format").getAsInt();
    }

    /** Gibt die bereinigte Zeile zurueck, oder null wenn der Typ nicht im Bericht vorkommen darf. */
    public JsonObject filterLine(JsonObject line, WorldMapper worlds) {
        if (!line.has("type") || !line.get("type").isJsonPrimitive()) return null;
        String type = line.get("type").getAsString();
        JsonElement spec = schema.getAsJsonObject("types").get(type);
        if (spec == null) return null;
        JsonObject fields = spec.isJsonPrimitive() ? schema.getAsJsonObject("shared").getAsJsonObject(spec.getAsString()) : spec.getAsJsonObject();
        // Welten in der Reihenfolge der Liste nummerieren, damit world_1 die erste ist
        if (line.has("worlds") && line.get("worlds").isJsonArray()) {
            for (JsonElement e : line.getAsJsonArray("worlds")) {
                if (e.isJsonObject() && e.getAsJsonObject().has("name") && e.getAsJsonObject().get("name").isJsonPrimitive()) {
                    worlds.map(e.getAsJsonObject().get("name").getAsString());
                }
            }
        }
        JsonObject out = filterObject(fields, line, worlds);
        if (!out.has("time") || !out.has("type")) return null;
        return out;
    }

    private JsonObject filterObject(JsonObject fields, JsonObject in, WorldMapper worlds) {
        JsonObject out = new JsonObject();
        for (Map.Entry<String, JsonElement> f : fields.entrySet()) {
            JsonElement v = in.get(f.getKey());
            if (v == null || v.isJsonNull()) continue;
            JsonElement clean = filterValue(f.getValue(), v, worlds);
            if (clean != null) out.add(f.getKey(), clean);
        }
        return out;
    }

    private JsonElement filterValue(JsonElement spec, JsonElement v, WorldMapper worlds) {
        if (spec.isJsonObject()) {
            JsonObject s = spec.getAsJsonObject();
            if (s.has("obj")) {
                if (!v.isJsonObject()) return null;
                return filterObject(schema.getAsJsonObject("objects").getAsJsonObject(s.get("obj").getAsString()), v.getAsJsonObject(), worlds);
            }
            if (s.has("list")) {
                if (!v.isJsonArray()) return null;
                JsonObject item = schema.getAsJsonObject("objects").getAsJsonObject(s.get("list").getAsString());
                JsonArray arr = new JsonArray();
                for (JsonElement e : v.getAsJsonArray()) {
                    if (e.isJsonObject() && arr.size() < 64) arr.add(filterWorldEntry(item, e.getAsJsonObject(), worlds));
                }
                return arr;
            }
            return null;
        }
        String[] parts = spec.getAsString().split(":", 2);
        String kind = parts[0];
        String arg = parts.length > 1 ? parts[1] : "";
        switch (kind) {
            case "time": {
                if (!v.isJsonPrimitive()) return null;
                String t = v.getAsString();
                return TIME.matcher(t).matches() ? new JsonPrimitive(t) : null;
            }
            case "int": {
                if (!v.isJsonPrimitive() || !v.getAsJsonPrimitive().isNumber()) return null;
                double d = v.getAsDouble();
                return Math.abs(d) < 9e15 ? new JsonPrimitive((long) d) : null;
            }
            case "num": {
                if (!v.isJsonPrimitive() || !v.getAsJsonPrimitive().isNumber()) return null;
                double d = v.getAsDouble();
                return Double.isFinite(d) && Math.abs(d) < 9e15 ? new JsonPrimitive(d) : null;
            }
            case "bool":
                return v.isJsonPrimitive() && v.getAsJsonPrimitive().isBoolean() ? v : null;
            case "text": {
                if (!v.isJsonPrimitive()) return null;
                return new JsonPrimitive(cleanText(v.getAsString(), Integer.parseInt(arg), worlds));
            }
            case "version": {
                if (!v.isJsonPrimitive()) return null;
                String s = v.getAsString();
                return new JsonPrimitive(VERSION.matcher(s).matches() ? s : "unknown");
            }
            case "world":
                return v.isJsonPrimitive() ? new JsonPrimitive(worlds.map(v.getAsString())) : null;
            case "worldlist": {
                if (!v.isJsonArray()) return null;
                JsonArray a = new JsonArray();
                for (JsonElement e : v.getAsJsonArray()) if (e.isJsonPrimitive() && a.size() < 64) a.add(worlds.map(e.getAsString()));
                return a;
            }
            case "numlist": {
                if (!v.isJsonArray()) return null;
                JsonArray a = new JsonArray();
                for (JsonElement e : v.getAsJsonArray()) {
                    if (e.isJsonPrimitive() && e.getAsJsonPrimitive().isNumber() && Double.isFinite(e.getAsDouble()) && a.size() < 256) a.add(e.getAsDouble());
                }
                return a;
            }
            case "enum": {
                if (!v.isJsonPrimitive()) return null;
                String s = v.getAsString();
                for (String o : arg.split("\\|")) if (o.equals(s)) return new JsonPrimitive(s);
                return null;
            }
            case "const":
                return v.isJsonPrimitive() && v.getAsString().equals(arg) ? v : null;
            default:
                return null;
        }
    }

    private JsonObject filterWorldEntry(JsonObject fields, JsonObject in, WorldMapper worlds) {
        JsonObject out = filterObject(fields, in, worlds);
        if (in.has("name") && in.get("name").isJsonPrimitive() && fields.has("env")) {
            out.addProperty("env", worlds.envOf(in.get("name").getAsString()));
        }
        return out;
    }

    private String cleanText(String s, int limit, WorldMapper worlds) {
        for (String real : worlds.known()) {
            if (real.isEmpty() || !s.contains(real)) continue;
            // nur ganze Woerter, sonst zerlegt ein Weltname wie "a" jeden Text
            s = Pattern.compile("(?<![A-Za-z0-9_])" + Pattern.quote(real) + "(?![A-Za-z0-9_])")
                    .matcher(s).replaceAll(java.util.regex.Matcher.quoteReplacement(worlds.map(real)));
        }
        s = BAD_CHARS.matcher(s).replaceAll("_");
        s = IPV4.matcher(s).replaceAll("x");
        s = IPV6.matcher(s).replaceAll("x");
        s = UUID.matcher(s).replaceAll("x");
        s = MAIL.matcher(s).replaceAll("x");
        return s.length() > limit ? s.substring(0, limit) : s;
    }
}
