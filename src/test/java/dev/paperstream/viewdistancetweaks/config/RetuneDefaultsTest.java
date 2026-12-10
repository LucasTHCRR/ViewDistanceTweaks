package dev.paperstream.viewdistancetweaks.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Config version 4 changed six shipped defaults. A server that never touched them should end
 * up exactly where a fresh install starts; a server that did should keep what it chose.
 */
class RetuneDefaultsTest {

    private static String shipped() throws Exception {
        try (InputStream in = RetuneDefaultsTest.class.getResourceAsStream("/config.yml")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** The bundled file as 2.13 shipped it: same text, old values, version 3. */
    private static String asVersion3(String yaml) {
        return replaceOnce(yaml, new String[][]{
                {"version: " + VdtConfig.CURRENT_CONFIG_VERSION + "\n", "version: 3\n"},
                {"\nticks-per-check: 200\n", "\nticks-per-check: 600\n"},
                {"\npassed-checks-for-increase: 9\n", "\npassed-checks-for-increase: 3\n"},
                {"collection-period: 200\n", "collection-period: 1200\n"},
                {"chunk-generation-safeguard:\n  enabled: true\n", "chunk-generation-safeguard:\n  enabled: false\n"},
                {"chunks-per-second-threshold: 8\n", "chunks-per-second-threshold: 15\n"},
                {"emergency-view-distance: 8\n", "emergency-view-distance: -1\n"},
                {"passed-checks-for-increase: 60  #", "passed-checks-for-increase: 20  #"},
        });
    }

    private static String replaceOnce(String s, String[][] pairs) {
        for (String[] p : pairs) {
            int at = s.indexOf(p[0]);
            assertTrue(at >= 0 && s.indexOf(p[0], at + 1) < 0, "expected exactly one '" + p[0].trim() + "'");
            s = s.replace(p[0], p[1]);
        }
        return s;
    }

    @Test
    @DisplayName("an untouched 2.13 config becomes the bundled 2.14 config, byte for byte")
    void untouchedOldConfigMatchesFreshInstall(@TempDir Path dir) throws Exception {
        String shipped = shipped();
        Path user = dir.resolve("config.yml");
        Files.writeString(user, asVersion3(shipped));

        ConfigUpgrader.Result result = ConfigUpgrader.upgrade(user, shipped, VdtConfig.CURRENT_CONFIG_VERSION);

        String out = Files.readString(user);
        assertTrue(out.contains("ticks-per-check: 200  # new default since 2.14, was 600\n"), "each moved line says what it was");
        assertEquals(shipped, out.replaceAll("  # (new default since|tripled in) 2\\.14[^\\n]*", ""),
                "apart from those notes the file is the one a fresh install gets");
        assertEquals(7, result.retuned().size(), result.retuned().toString());
    }

    @Test
    @DisplayName("a 2.14 config gets the diagnostics block added, switched off")
    void diagnosticsBlockArrives(@TempDir Path dir) throws Exception {
        String shipped = shipped();
        int start = shipped.indexOf("# ============================================================\n#   DIAGNOSTICS");
        int end = shipped.indexOf("# ============================================================\n#   PROFILES");
        assertTrue(start > 0 && end > start, "diagnostics block sits before profiles");
        Path user = dir.resolve("config.yml");
        Files.writeString(user, (shipped.substring(0, start) + shipped.substring(end))
                .replace("version: " + VdtConfig.CURRENT_CONFIG_VERSION + "\n", "version: 4\n"));

        ConfigUpgrader.Result result = ConfigUpgrader.upgrade(user, shipped, VdtConfig.CURRENT_CONFIG_VERSION);

        String out = Files.readString(user);
        assertTrue(result.added().contains("diagnostics"), result.added().toString());
        assertTrue(out.contains("diagnostics:\n  enabled: false\n"), "recording stays off until an admin asks for it");
        assertTrue(out.contains("version: " + VdtConfig.CURRENT_CONFIG_VERSION + "\n"));
    }

    @Test
    @DisplayName("values an admin changed are left alone")
    void customValuesSurvive() {
        String old = """
                version: 3
                ticks-per-check: 400
                passed-checks-for-increase: 5
                reactive-mode-settings:
                  mspt-tracker-settings:
                    collection-period: 600
                chunk-generation-safeguard:
                  enabled: false
                  chunks-per-second-threshold: 20
                  emergency-view-distance: 6
                """;
        List<String> changed = new ArrayList<>();
        String out = ConfigUpgrader.retune(old, 3, changed);

        // enabled: false is indistinguishable from the old default, so it does move
        assertEquals(List.of("chunk-generation-safeguard.enabled"), changed);
        assertEquals(old.replace("  enabled: false", "  enabled: true  # new default since 2.14, was false"), out);
    }

    @Test
    @DisplayName("a faster check interval keeps the climbing pace the admin chose")
    void passedChecksScaleWithTheInterval() {
        String old = """
                ticks-per-check: 600   # every 30s
                passed-checks-for-increase: 5
                profiles:
                  event-mode:
                    passed-checks-for-increase: 20  # reluctant
                  my-profile:
                    passed-checks-for-increase: 4
                world-settings:
                  default:
                    # ticks-per-check: 200
                """;
        List<String> changed = new ArrayList<>();
        String out = ConfigUpgrader.retune(old, 3, changed);

        assertTrue(out.contains("ticks-per-check: 200   # every 30s\n"), out);
        assertTrue(out.contains("\npassed-checks-for-increase: 15  # tripled in 2.14 with ticks-per-check, was 5\n"), out);
        assertTrue(out.contains("passed-checks-for-increase: 60  # reluctant\n"), out);
        assertTrue(out.contains("    passed-checks-for-increase: 12  # tripled in 2.14 with ticks-per-check, was 4\n"), out);
        assertTrue(out.contains("    # ticks-per-check: 200\n"), "commented lines are not touched");
    }

    @Test
    @DisplayName("a custom interval means the confirmation counts are not scaled either")
    void customIntervalLeavesCountsAlone() {
        String old = "ticks-per-check: 300\npassed-checks-for-increase: 3\n";
        List<String> changed = new ArrayList<>();
        assertEquals(old, ConfigUpgrader.retune(old, 3, changed));
        assertTrue(changed.isEmpty(), changed.toString());
    }

    @Test
    @DisplayName("a file already on version 4 is never retuned, even with old values in it")
    void currentVersionIsNotRetuned() {
        String file = "ticks-per-check: 600\nchunk-generation-safeguard:\n  enabled: false\n";
        List<String> changed = new ArrayList<>();
        assertEquals(file, ConfigUpgrader.retune(file, 4, changed));
        assertTrue(changed.isEmpty());
    }

    @Test
    @DisplayName("Windows line endings survive a retune")
    void crlf() {
        String old = "ticks-per-check: 600\r\nchunk-generation-safeguard:\r\n  chunks-per-second-threshold: 15\r\n";
        String out = ConfigUpgrader.retune(old, 3, new ArrayList<>());
        assertEquals("ticks-per-check: 200  # new default since 2.14, was 600\r\nchunk-generation-safeguard:\r\n"
                + "  chunks-per-second-threshold: 8  # new default since 2.14, was 15\r\n", out);
    }

    @Test
    @DisplayName("min-mspt 20 from 2.15.1 moves to 30, a value the admin chose stays, version 6 is left alone")
    void minMsptMovesToThirty() {
        String file = "chunk-generation-safeguard:\n  min-mspt: 20\n";
        List<String> changed = new ArrayList<>();
        assertEquals("chunk-generation-safeguard:\n  min-mspt: 30  # new default since 2.16, was 20\n",
                ConfigUpgrader.retune(file, 5, changed));
        assertEquals(List.of("chunk-generation-safeguard.min-mspt"), changed);

        String custom = "chunk-generation-safeguard:\n  min-mspt: 25\n";
        assertEquals(custom, ConfigUpgrader.retune(custom, 5, new ArrayList<>()));
        assertEquals(file, ConfigUpgrader.retune(file, 6, new ArrayList<>()));
    }
}
