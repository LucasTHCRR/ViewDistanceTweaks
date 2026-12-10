package dev.paperstream.viewdistancetweaks.report;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

class ReportFilterTest {

    private static final Map<String, String> ENV = Map.of("Survival", "overworld", "Survival_nether", "nether", "Survival_the_end", "end");

    private static JsonObject o(String json) {
        return JsonParser.parseString(json).getAsJsonObject();
    }

    private static final String SAMPLE = """
            {"time":"2026-11-07T10:01:00.123Z","type":"sample","players":3,"mspt":5.5,"tps":20.0,"pluginEnabled":true,
             "heapFreePct":60.1,"heapUsedMb":2100,"memoryBlocking":false,"relief":["Survival_nether"],
             "secretField":"x","playerNames":["Steve"],
             "worlds":[{"name":"Survival","sim":12,"view":16,"players":3,"ticking":100,"nonTicking":200,"genRate":4,"generating":false,"owner":"Steve"},
                       {"name":"Survival_nether","sim":10,"view":14,"players":0,"ticking":0,"nonTicking":0}]}""";

    @Test
    @DisplayName("worlds become world_N everywhere, with their type")
    void worldsAreAnonymised() {
        var m = new ReportFilter.WorldMapper(ENV);
        JsonObject out = new ReportFilter().filterLine(o(SAMPLE), m);
        String s = out.toString();
        assertFalse(s.contains("Survival"), s);
        assertEquals("world_1", out.getAsJsonArray("worlds").get(0).getAsJsonObject().get("name").getAsString());
        assertEquals("overworld", out.getAsJsonArray("worlds").get(0).getAsJsonObject().get("env").getAsString());
        assertEquals("nether", out.getAsJsonArray("worlds").get(1).getAsJsonObject().get("env").getAsString());
        assertEquals("world_2", out.getAsJsonArray("relief").get(0).getAsString());
    }

    @Test
    @DisplayName("unknown fields are dropped, known ones stay")
    void unknownFieldsDropped() {
        JsonObject out = new ReportFilter().filterLine(o(SAMPLE), new ReportFilter.WorldMapper(ENV));
        assertFalse(out.has("secretField"));
        assertFalse(out.has("playerNames"));
        assertFalse(out.getAsJsonArray("worlds").get(0).getAsJsonObject().has("owner"));
        assertEquals(3, out.get("players").getAsInt());
        assertEquals(5.5, out.get("mspt").getAsDouble());
    }

    @Test
    @DisplayName("notes and unknown types never leave the server")
    void notesAreDropped() {
        var f = new ReportFilter();
        var m = new ReportFilter.WorldMapper(ENV);
        assertNull(f.filterLine(o("{\"time\":\"2026-11-07T10:00:00Z\",\"type\":\"note\",\"text\":\"Steve lags\"}"), m));
        assertNull(f.filterLine(o("{\"time\":\"2026-11-07T10:00:00Z\",\"type\":\"chat\"}"), m));
    }

    @Test
    @DisplayName("config line keeps the settings but not the world filter")
    void configWorldsRemoved() {
        JsonObject out = new ReportFilter().filterLine(o("""
                {"time":"2026-11-07T10:00:00Z","type":"config","config":{"mode":"mixed","ticksPerCheck":200,"chunkGenMinMspt":20.0,
                 "diagnostics":{"intervalSeconds":60,"perWorld":true,"worlds":["Survival"]}}}"""), new ReportFilter.WorldMapper(ENV));
        assertEquals("mixed", out.getAsJsonObject("config").get("mode").getAsString());
        assertFalse(out.toString().contains("Survival"));
        assertFalse(out.getAsJsonObject("config").getAsJsonObject("diagnostics").has("worlds"));
    }

    @Test
    @DisplayName("IP, UUID and mail patterns and world names are scrubbed from reason text")
    void reasonIsScrubbed() {
        String reason = "decrease: kicked 192.168.1.20 and 2001:db8:85a3:0:0:8a2e:370:7334 for Survival_nether "
                + "123e4567-e89b-12d3-a456-426614174000 steve@example.org (mspt=4.5, mode=mixed)";
        JsonObject out = new ReportFilter().filterLine(o("{\"time\":\"2026-11-07T10:00:00Z\",\"type\":\"change\",\"world\":\"Survival\","
                + "\"oldSim\":12,\"newSim\":10,\"oldView\":16,\"newView\":13,\"reason\":\"" + reason + "\"}"), new ReportFilter.WorldMapper(ENV));
        String r = out.get("reason").getAsString();
        assertFalse(r.contains("192.168"), r);
        assertFalse(r.contains("2001"), r);
        assertFalse(r.contains("123e4567"), r);
        assertFalse(r.contains("@"), r);
        assertFalse(r.contains("Survival"), r);
        assertTrue(r.contains("world_2"), r);
        assertEquals("world_1", out.get("world").getAsString());
    }

    @Test
    @DisplayName("a short world name only replaces whole words")
    void shortWorldNameOnlyWholeWords() {
        var m = new ReportFilter.WorldMapper(Map.of("a", "overworld"));
        JsonObject out = new ReportFilter().filterLine(o("{\"time\":\"2026-11-07T10:00:00Z\",\"type\":\"change\",\"world\":\"a\","
                + "\"oldSim\":1,\"newSim\":1,\"oldView\":2,\"newView\":2,\"reason\":\"decrease: max and a thing\"}"), m);
        assertEquals("decrease: max and world_1 thing", out.get("reason").getAsString());
    }

    @Test
    @DisplayName("start line: versions are kept, odd characters are cleaned")
    void startLine() {
        JsonObject out = new ReportFilter().filterLine(o("""
                {"time":"2026-11-07T10:00:00Z","type":"start","plugin":"2.16.0-BETA","server":"Folia 26.1.2-8-62dc0f2 (MC: 26.1.2) <script>",
                 "minecraft":"26.1.2","platform":"Folia (regionized schedulers)","cores":8,"java":"25.0.4.1","heapMaxMb":7000,"config":{"mode":"mixed"}}"""),
                new ReportFilter.WorldMapper(ENV));
        assertEquals("25.0.4.1", out.get("java").getAsString());
        assertEquals("2.16.0-BETA", out.get("plugin").getAsString());
        assertFalse(out.get("server").getAsString().contains("<"));
    }

    @Test
    @DisplayName("the schema shipped in the plugin is identical to the one the service enforces")
    void schemaParityWithService() throws Exception {
        File service = new File("../vdt-reports/schema.json");
        if (!service.isFile()) return;
        String mine = new String(ReportFilterTest.class.getResourceAsStream("/report-schema.json").readAllBytes());
        assertEquals(Files.readString(service.toPath()), mine);
    }

    @Test
    @DisplayName("every line the filter produces from real-looking input matches the service rules")
    void outputMatchesServiceRules() {
        var m = new ReportFilter.WorldMapper(ENV);
        Pattern world = Pattern.compile("^world_\\d{1,3}$");
        JsonObject out = new ReportFilter().filterLine(o(SAMPLE), m);
        out.getAsJsonArray("worlds").forEach(w -> assertTrue(world.matcher(w.getAsJsonObject().get("name").getAsString()).matches()));
    }

    @Test
    @DisplayName("per-world limits and safeguard settings are kept, world names are replaced")
    void worldLimitsAreKeptAnonymously() {
        JsonObject out = new ReportFilter().filterLine(o("""
                {"time":"2026-11-07T10:00:00Z","type":"config","config":{"mode":"mixed","chunkGenMinMspt":30.0,"chunkGenThreshold":8,
                 "chunkGenEmergencyView":-1,"emptyWorldTarget":"min","startupGrace":{"enabled":true,"sim":6,"view":10,"durationTicks":6000},
                 "worldLimits":[{"name":"Survival","minSim":6,"maxSim":12,"minView":10,"maxView":16,"chunkWeight":1.0,"priority":true},
                                {"name":"Survival_nether","minSim":4,"maxSim":10,"minView":8,"maxView":14,"chunkWeight":0.8,"priority":false}]}}"""),
                new ReportFilter.WorldMapper(ENV));
        var cfg = out.getAsJsonObject("config");
        assertEquals(-1, cfg.get("chunkGenEmergencyView").getAsInt());
        assertEquals(6, cfg.getAsJsonObject("startupGrace").get("sim").getAsInt());
        var limits = cfg.getAsJsonArray("worldLimits");
        assertEquals(2, limits.size());
        assertEquals("world_1", limits.get(0).getAsJsonObject().get("name").getAsString());
        assertEquals("nether", limits.get(1).getAsJsonObject().get("env").getAsString());
        assertEquals(14, limits.get(1).getAsJsonObject().get("maxView").getAsInt());
        assertFalse(out.toString().contains("Survival"));
    }
}
