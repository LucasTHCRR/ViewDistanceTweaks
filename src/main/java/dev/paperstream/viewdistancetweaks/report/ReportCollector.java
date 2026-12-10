package dev.paperstream.viewdistancetweaks.report;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.zip.GZIPInputStream;

/** Liest die Diagnose-Dateien der letzten Stunden, noch ohne Schwaerzung. */
public final class ReportCollector {

    static final int MAX_LINES = 25000;

    private ReportCollector() {}

    public static List<JsonObject> collect(File folder, Instant from) {
        List<JsonObject> out = new ArrayList<>();
        if (folder == null || !folder.isDirectory()) return out;
        File[] files = folder.listFiles((d, n) -> n.endsWith(".jsonl") || n.endsWith(".jsonl.gz"));
        if (files == null) return out;
        Arrays.sort(files, Comparator.comparing(File::getName));
        JsonObject lastStartBefore = null;
        boolean startInWindow = false;
        // nur Dateien der letzten drei Tage, die Namen tragen das lokale Datum
        String oldest = from.minusSeconds(3 * 86400L).toString().substring(0, 10);
        for (File f : files) {
            if (f.getName().compareTo(oldest) < 0) continue;
            try (BufferedReader r = new BufferedReader(new InputStreamReader(
                    f.getName().endsWith(".gz") ? new GZIPInputStream(Files.newInputStream(f.toPath())) : Files.newInputStream(f.toPath()),
                    StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    if (line.isBlank() || line.charAt(0) != '{') continue;
                    JsonObject o;
                    try {
                        o = JsonParser.parseString(line).getAsJsonObject();
                    } catch (Exception e) {
                        continue;
                    }
                    if (!o.has("time") || !o.has("type")) continue;
                    Instant t;
                    try {
                        t = Instant.parse(o.get("time").getAsString());
                    } catch (Exception e) {
                        continue;
                    }
                    boolean isStart = o.get("type").getAsString().equals("start");
                    if (t.isBefore(from)) {
                        if (isStart) lastStartBefore = o;
                        continue;
                    }
                    if (isStart) startInWindow = true;
                    out.add(o);
                }
            } catch (Exception ignored) {
                // eine kaputte Datei darf den Bericht nicht verhindern
            }
        }
        if (!startInWindow && lastStartBefore != null) out.add(0, lastStartBefore);
        return limit(out);
    }

    /** Zu viele Zeilen: alle Aenderungen behalten, von den Messwerten nur die neuesten. */
    static List<JsonObject> limit(List<JsonObject> lines) {
        if (lines.size() <= MAX_LINES) return lines;
        List<JsonObject> keep = new ArrayList<>();
        int dropSamples = Math.max(lines.size() - MAX_LINES, 0);
        for (JsonObject o : lines) {
            String t = o.get("type").getAsString();
            boolean sample = t.equals("sample") || t.equals("spike");
            if (sample && dropSamples > 0) {
                dropSamples--;
                continue;
            }
            keep.add(o);
        }
        return keep;
    }
}
