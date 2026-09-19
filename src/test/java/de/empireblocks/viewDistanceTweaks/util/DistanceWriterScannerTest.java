package de.empireblocks.viewDistanceTweaks.util;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Turning "something else writes this" into "here is what to look at".
 *
 * The scan searches bytecode for the Bukkit setter names, which is why it reports capability
 * and not guilt: everything it can prove is that a plugin contains the call. These tests pin
 * that boundary as much as the matching itself, because a caller that presented the result as
 * an accusation would get someone to delete a working plugin.
 */
class DistanceWriterScannerTest {

    /** Writes a jar holding one class-shaped entry with the given bytes, plus a plugin.yml. */
    private File jar(Path dir, String fileName, String pluginName, String classBody) throws Exception {
        File file = dir.resolve(fileName).toFile();
        try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(file))) {
            if (pluginName != null) {
                zip.putNextEntry(new ZipEntry("plugin.yml"));
                zip.write(("name: " + pluginName + "\nversion: 1.0\nmain: Main\n")
                        .getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
            zip.putNextEntry(new ZipEntry("com/example/Main.class"));
            // Real class files start with 0xCAFEBABE and hold names in the constant pool as
            // plain UTF-8; for a byte search that is all the shape that matters.
            zip.write(new byte[]{(byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE});
            zip.write(classBody.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        return file;
    }

    @Test
    @DisplayName("a plugin that calls the setter is listed under its plugin.yml name")
    void callerIsFound(@TempDir Path dir) throws Exception {
        jar(dir, "lagfixer.jar", "LagFixer", "org/bukkit/WorldsetViewDistance(I)V");
        jar(dir, "quiet.jar", "QuietPlugin", "org/bukkit/WorldgetName()Ljava/lang/String;");

        List<String> found = DistanceWriterScanner.candidates(dir.toFile());

        assertEquals(List.of("LagFixer"), found,
                "only the jar containing the call belongs in the list");
    }

    @Test
    @DisplayName("the simulation setter counts too")
    void simulationSetterIsFound(@TempDir Path dir) throws Exception {
        jar(dir, "sim.jar", "SimPlugin", "setSimulationDistance");
        assertEquals(List.of("SimPlugin"), DistanceWriterScanner.candidates(dir.toFile()));
    }

    @Test
    @DisplayName("a jar without plugin.yml falls back to its file name")
    void fileNameFallback(@TempDir Path dir) throws Exception {
        jar(dir, "nameless.jar", null, "setViewDistance");
        assertEquals(List.of("nameless"), DistanceWriterScanner.candidates(dir.toFile()));
    }

    @Test
    @DisplayName("nothing but jars is examined, and a broken one does not stop the scan")
    void nonJarsAndBrokenJarsAreSkipped(@TempDir Path dir) throws Exception {
        java.nio.file.Files.writeString(dir.resolve("config.yml"), "setViewDistance: 12");
        java.nio.file.Files.writeString(dir.resolve("broken.jar"), "this is not a zip");
        jar(dir, "real.jar", "Real", "setViewDistance");

        List<String> found = DistanceWriterScanner.candidates(dir.toFile());

        assertEquals(List.of("Real"), found,
                "a yml mentioning the name is not a caller, and an unreadable jar is not a verdict");
    }

    @Test
    @DisplayName("a missing plugins folder is not an error")
    void missingFolder() {
        assertTrue(DistanceWriterScanner.candidates(new File("/nonexistent-" + System.nanoTime())).isEmpty());
        assertTrue(DistanceWriterScanner.candidates(null).isEmpty());
    }

    /**
     * The known limit, pinned deliberately. Player#setViewDistance spells the same as the
     * world method, so a plugin that only ever changes one player's view matches. That is
     * acceptable for a hint and unacceptable for an accusation, which is exactly why the
     * warning says "can" rather than "did".
     */
    @Test
    @DisplayName("a per-player plugin matches too, which is why this is a hint and not a verdict")
    void perPlayerPluginAlsoMatches(@TempDir Path dir) throws Exception {
        jar(dir, "perplayer.jar", "PerPlayerView", "org/bukkit/entity/PlayersetViewDistance(I)V");

        assertEquals(List.of("PerPlayerView"), DistanceWriterScanner.candidates(dir.toFile()),
                "the scan cannot tell the two apart, and the wording has to carry that");
    }

    @Test
    @DisplayName("several callers are all reported, in a stable order")
    void multipleCallersAreStable(@TempDir Path dir) throws Exception {
        jar(dir, "b.jar", "Beta", "setViewDistance");
        jar(dir, "a.jar", "Alpha", "setViewDistance");
        jar(dir, "c.jar", "Gamma", "getViewDistance");

        List<String> found = DistanceWriterScanner.candidates(dir.toFile());

        assertEquals(List.of("Alpha", "Beta"), found, "sorted by file name, so the line is reproducible");
        assertFalse(found.contains("Gamma"), "a getter is not a writer");
    }
}
