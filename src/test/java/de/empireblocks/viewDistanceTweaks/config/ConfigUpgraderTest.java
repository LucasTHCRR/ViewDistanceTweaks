package de.empireblocks.viewDistanceTweaks.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Topping up an old config.yml without destroying it.
 *
 * This writes to a file the server owner tuned by hand, so the tests care as much about what
 * it leaves alone as about what it adds: existing values, their comments, and anything the
 * plugin does not know about all have to survive untouched.
 */
class ConfigUpgraderTest {

    /** Stands in for the bundled file: two known blocks, each with its comments. */
    private static final String SHIPPED = """
            # The file version, checked on load.
            version: 2

            # Whether the plugin does anything at all.
            enabled: true

            # Tells you when a new version exists. Never installs anything.
            update-notify: true

            # Builds terrain ahead of time while nobody is online.
            idle-pregeneration:
              enabled: false
              # How far out to build, in chunks.
              radius: 250

            # Loads chunks ahead of fast-moving players.
            predictive-preloading:
              enabled: false
              lookahead-chunks: 4
            """;

    /** A config from an older build: no pre-generation, no pre-loading, version 1, tuned. */
    private static final String OLD_USER_CONFIG = """
            version: 1

            # I turned this off on purpose, do not touch it.
            enabled: false

            update-notify: false

            # my own note that no version of the plugin ever wrote
            some-setting-the-plugin-forgot: 42
            """;

    private Path write(Path dir, String content) throws Exception {
        Path f = dir.resolve("config.yml");
        Files.writeString(f, content, StandardCharsets.UTF_8);
        return f;
    }

    @Test
    @DisplayName("missing blocks are appended with their comments, and nothing else moves")
    void appendsMissingBlocksAndKeepsTheRest(@TempDir Path dir) throws Exception {
        Path file = write(dir, OLD_USER_CONFIG);

        var result = ConfigUpgrader.upgrade(file, SHIPPED, 2);
        String after = Files.readString(file, StandardCharsets.UTF_8);

        assertEquals(java.util.List.of("idle-pregeneration", "predictive-preloading"), result.added());
        assertTrue(result.versionBumped());

        // What the user had is still exactly what the user has.
        assertTrue(after.contains("enabled: false"), "their value must survive");
        assertTrue(after.contains("# I turned this off on purpose, do not touch it."),
                "and so must their comment");
        assertTrue(after.contains("update-notify: false"), "an option they set stays set");
        assertTrue(after.contains("some-setting-the-plugin-forgot: 42"),
                "a key the plugin knows nothing about must not be dropped");

        // And the new blocks arrived, explanations included.
        assertTrue(after.contains("idle-pregeneration:"), after);
        assertTrue(after.contains("# How far out to build, in chunks."),
                "an appended block keeps the comments that explain it");
        assertTrue(after.contains("predictive-preloading:"), after);
        assertEquals(2, ConfigUpgrader.readVersion(after), "the version marker moved up");
    }

    @Test
    @DisplayName("the previous file is kept as a backup before anything is written")
    void keepsABackup(@TempDir Path dir) throws Exception {
        Path file = write(dir, OLD_USER_CONFIG);
        ConfigUpgrader.upgrade(file, SHIPPED, 2);

        Path backup = dir.resolve("config.yml.bak");
        assertTrue(Files.exists(backup), "a backup must exist");
        assertEquals(OLD_USER_CONFIG, Files.readString(backup, StandardCharsets.UTF_8),
                "and it must be the file as it was before the upgrade");
    }

    @Test
    @DisplayName("a file that is already current is left completely alone")
    void currentFileIsUntouched(@TempDir Path dir) throws Exception {
        Path file = write(dir, SHIPPED);
        byte[] before = Files.readAllBytes(file);

        var result = ConfigUpgrader.upgrade(file, SHIPPED, 2);

        assertFalse(result.changedAnything(), "nothing to do");
        assertArrayEquals(before, Files.readAllBytes(file), "and so nothing was written");
        assertFalse(Files.exists(dir.resolve("config.yml.bak")),
                "no backup either, because there was no write to protect against");
    }

    @Test
    @DisplayName("a complete file with an old marker only gets the marker")
    void onlyTheVersionMoves(@TempDir Path dir) throws Exception {
        Path file = write(dir, SHIPPED.replace("version: 2", "version: 1"));

        var result = ConfigUpgrader.upgrade(file, SHIPPED, 2);

        assertTrue(result.added().isEmpty(), "nothing was missing");
        assertTrue(result.versionBumped());
        assertEquals(2, ConfigUpgrader.readVersion(Files.readString(file, StandardCharsets.UTF_8)));
    }

    @Test
    @DisplayName("running it twice adds nothing the second time")
    void isIdempotent(@TempDir Path dir) throws Exception {
        Path file = write(dir, OLD_USER_CONFIG);
        ConfigUpgrader.upgrade(file, SHIPPED, 2);
        String afterFirst = Files.readString(file, StandardCharsets.UTF_8);

        var second = ConfigUpgrader.upgrade(file, SHIPPED, 2);

        assertFalse(second.changedAnything(), "the second pass has nothing left to do");
        assertEquals(afterFirst, Files.readString(file, StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("a commented-out key does not count as set")
    void commentedOutKeyIsStillMissing() {
        assertFalse(ConfigUpgrader.declaresKey("# idle-pregeneration:\n  enabled: true", "idle-pregeneration"),
                "a key that is commented out is not configured");
        assertTrue(ConfigUpgrader.declaresKey("idle-pregeneration:\n  enabled: true", "idle-pregeneration"));
        assertFalse(ConfigUpgrader.declaresKey("  idle-pregeneration: true", "idle-pregeneration"),
                "a nested key of the same name is not the top-level block");
    }

    @Test
    @DisplayName("a file with no version marker at all gets one")
    void versionIsIntroducedWhenAbsent() {
        String out = ConfigUpgrader.setVersion("enabled: true\n", 2);
        assertTrue(out.startsWith("version: 2"), out);
        assertTrue(out.contains("enabled: true"), "and the rest is still there");
    }

    @Test
    @DisplayName("blocks are split with the comments that introduce them")
    void blocksCarryTheirComments() {
        var blocks = ConfigUpgrader.topLevelBlocks(SHIPPED);
        assertTrue(blocks.containsKey("idle-pregeneration"), blocks.keySet().toString());

        String block = blocks.get("idle-pregeneration");
        assertTrue(block.startsWith("# Builds terrain ahead of time"), block);
        assertTrue(block.contains("radius: 250"), block);
        assertFalse(block.contains("predictive-preloading"), "and stop before the next key: " + block);
        assertFalse(block.contains("# Loads chunks ahead"),
                "the next key's comments belong to it, not to this block: " + block);
    }

    private static void assertArrayEquals(byte[] a, byte[] b, String message) {
        org.junit.jupiter.api.Assertions.assertArrayEquals(a, b, message);
    }
}
