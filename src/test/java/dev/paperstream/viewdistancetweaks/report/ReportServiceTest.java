package dev.paperstream.viewdistancetweaks.report;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class ReportServiceTest {

    private static JsonObject o(String json) {
        return JsonParser.parseString(json).getAsJsonObject();
    }

    private static List<JsonObject> lines() {
        List<JsonObject> l = new ArrayList<>();
        l.add(o("{\"time\":\"2026-11-07T10:00:00Z\",\"type\":\"start\",\"plugin\":\"2.16.0-BETA\",\"server\":\"Paper 26.2\",\"minecraft\":\"26.2\",\"platform\":\"Paper\",\"cores\":4,\"java\":\"25.0.1\",\"heapMaxMb\":4096}"));
        l.add(o("{\"time\":\"2026-11-07T10:01:00Z\",\"type\":\"sample\",\"players\":1,\"mspt\":3.0,\"tps\":20.0,\"worlds\":[{\"name\":\"Home\",\"sim\":10,\"view\":14,\"players\":1}]}"));
        l.add(o("{\"time\":\"2026-11-07T10:02:00Z\",\"type\":\"note\",\"text\":\"Steve says hi\"}"));
        return l;
    }

    @Test
    @DisplayName("build packs only anonymised lines and counts worlds")
    void buildIsAnonymousAndGzipped() throws Exception {
        var b = ReportService.buildFrom(lines(), Map.of("Home", "overworld"));
        assertNotNull(b);
        assertEquals(2, b.lines());
        assertEquals(1, b.worlds());
        String text = new String(new GZIPInputStream(new ByteArrayInputStream(b.gz())).readAllBytes(), StandardCharsets.UTF_8);
        assertFalse(text.contains("Home"));
        assertFalse(text.contains("Steve"));
        assertTrue(text.contains("world_1"));
        assertEquals("2026-11-07T10:00:00Z", b.first());
        assertEquals("2026-11-07T10:01:00Z", b.last());
    }

    @Test
    @DisplayName("nothing to send without any measurement")
    void noSamplesNoReport() {
        assertNull(ReportService.buildFrom(lines().subList(0, 1), Map.of()));
        assertNull(ReportService.buildFrom(List.of(), Map.of()));
    }

    @Test
    @DisplayName("daily time parsing and due logic")
    void dailyDue() {
        assertEquals(LocalTime.of(4, 30), ReportService.parseDailyTime("04:30"));
        assertEquals(LocalTime.of(4, 5), ReportService.parseDailyTime("4:05"));
        assertNull(ReportService.parseDailyTime("25:99"));
        assertNull(ReportService.parseDailyTime("soon"));
        LocalDate today = LocalDate.of(2026, 11, 7);
        assertFalse(ReportService.due(LocalTime.of(4, 29), LocalTime.of(4, 30), "", today));
        assertTrue(ReportService.due(LocalTime.of(4, 30), LocalTime.of(4, 30), "", today));
        assertTrue(ReportService.due(LocalTime.of(23, 0), LocalTime.of(4, 30), "2026-11-06", today));
        assertFalse(ReportService.due(LocalTime.of(23, 0), LocalTime.of(4, 30), "2026-11-07", today));
    }

    @Test
    @DisplayName("collector reads plain and gzipped files, keeps the last start before the window")
    void collector(@TempDir File dir) throws Exception {
        String old = "{\"time\":\"2026-11-05T10:00:00Z\",\"type\":\"start\",\"plugin\":\"2.16.0-BETA\"}\n"
                + "{\"time\":\"2026-11-05T10:01:00Z\",\"type\":\"sample\",\"players\":1}\n";
        String recent = "{\"time\":\"2026-11-07T09:00:00Z\",\"type\":\"sample\",\"players\":2}\n"
                + "{\"time\":\"2026-11-07T09:01:00Z\",\"type\":\"change\"}\nnot json\n";
        try (var out = new GZIPOutputStream(Files.newOutputStream(new File(dir, "2026-11-05.jsonl.gz").toPath()))) {
            out.write(old.getBytes(StandardCharsets.UTF_8));
        }
        Files.writeString(new File(dir, "2026-11-07.jsonl").toPath(), recent);
        List<JsonObject> got = ReportCollector.collect(dir, Instant.parse("2026-11-07T00:00:00Z"));
        assertEquals(3, got.size());
        assertEquals("start", got.get(0).get("type").getAsString());
        assertEquals(2, got.stream().filter(x -> x.get("time").getAsString().startsWith("2026-11-07")).count());
    }

    @Test
    @DisplayName("store keeps the newest 20 reports and the last daily date")
    void store(@TempDir File dir) {
        var s = new ReportStore(dir);
        for (int i = 0; i < 25; i++) s.add(new ReportStore.Entry("id" + i, "https://x/r/id" + i, "k" + i, i, "manual"));
        assertEquals(20, s.list().size());
        assertEquals("id24", s.list().get(0).id());
        assertNotNull(s.find("id24"));
        s.remove("id24");
        assertNull(s.find("id24"));
        s.setLastDaily("2026-11-07");
        assertEquals("2026-11-07", s.lastDaily());
        assertEquals("2026-11-07", new ReportStore(dir).lastDaily());
    }

    @Test
    @DisplayName("upload and delete against a local server, headers and body as the service expects")
    void clientRoundTrip() throws Exception {
        AtomicReference<String> trigger = new AtomicReference<>();
        AtomicReference<String> contentType = new AtomicReference<>();
        AtomicReference<byte[]> body = new AtomicReference<>();
        AtomicReference<String> deleteKey = new AtomicReference<>();
        HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        srv.createContext("/api/v1/reports", ex -> {
            if (ex.getRequestMethod().equals("POST")) {
                trigger.set(ex.getRequestHeaders().getFirst("X-VDT-Trigger"));
                contentType.set(ex.getRequestHeaders().getFirst("Content-Type"));
                body.set(ex.getRequestBody().readAllBytes());
                byte[] r = "{\"id\":\"abc\",\"readKey\":\"rk\",\"deleteKey\":\"dk\",\"readUrl\":\"https://r.test/r/abc/rk\"}".getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(201, r.length);
                ex.getResponseBody().write(r);
            } else {
                deleteKey.set(ex.getRequestHeaders().getFirst("X-Delete-Key"));
                ex.sendResponseHeaders(deleteKey.get().equals("dk") ? 200 : 404, -1);
            }
            ex.close();
        });
        srv.start();
        try {
            String base = "http://127.0.0.1:" + srv.getAddress().getPort();
            var c = new ReportClient("2.16.0-BETA");
            var r = c.upload(base, new byte[]{1, 2, 3}, "daily");
            assertTrue(r.ok(), r.error());
            assertEquals("abc", r.id());
            assertEquals("dk", r.deleteKey());
            assertEquals("daily", trigger.get());
            assertEquals("application/gzip", contentType.get());
            assertArrayEquals(new byte[]{1, 2, 3}, body.get());
            assertNull(c.delete(base, "abc", "dk"));
            assertEquals("HTTP 404", c.delete(base, "abc", "wrong"));
        } finally {
            srv.stop(0);
        }
    }

    @Test
    @DisplayName("only https is accepted, plus localhost for development")
    void onlyHttps() {
        assertTrue(ReportClient.urlAllowed("https://reports.paperstream.dev"));
        assertTrue(ReportClient.urlAllowed("http://127.0.0.1:5100"));
        assertFalse(ReportClient.urlAllowed("http://reports.example.org"));
        assertFalse(new ReportClient("x").upload("http://reports.example.org", new byte[0], "manual").ok());
    }
}
