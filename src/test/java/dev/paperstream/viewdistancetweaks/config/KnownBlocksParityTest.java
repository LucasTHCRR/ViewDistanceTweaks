package dev.paperstream.viewdistancetweaks.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every block in the shipped config has to be one the upgrader knows about.
 *
 * KNOWN_BLOCKS is hand-maintained, and a block missing from it is invisible to the upgrade:
 * existing servers never receive the section, while the version marker is raised anyway, so
 * the upgrader goes quiet about it forever. The option then works from its code default and
 * nobody can find it in their file. Adding client-view-distance-cap walked straight into
 * this, which is why the list is now checked rather than remembered.
 */
class KnownBlocksParityTest {

    @Test
    @DisplayName("the upgrader knows every top-level block of the shipped config")
    void everyShippedBlockIsKnown() throws Exception {
        List<String> known = knownBlocks();
        List<String> unknown = new ArrayList<>();

        // Keys that are single values rather than sections an upgrade would carry over.
        List<String> scalars = List.of("version", "enabled", "adjustment-mode", "start-delay",
                "ticks-per-check", "passed-checks-for-increase", "passed-checks-for-decrease",
                "log-changes", "announce-changes-in-chat", "announce-format");

        Matcher m = Pattern.compile("^([A-Za-z0-9_-]+):", Pattern.MULTILINE).matcher(shippedConfig());
        while (m.find()) {
            String key = m.group(1);
            if (scalars.contains(key) || known.contains(key) || unknown.contains(key)) continue;
            // world-settings and the mode settings are merged child-wise, not as whole blocks
            if (key.equals("world-settings") || key.endsWith("-mode-settings")) continue;
            unknown.add(key);
        }

        assertTrue(unknown.isEmpty(),
                "these blocks ship but the upgrader would never add them to an existing "
                        + "config, while still raising its version marker: " + unknown
                        + "\nAdd them to ConfigUpgrader.KNOWN_BLOCKS.");
    }

    @SuppressWarnings("unchecked")
    private List<String> knownBlocks() throws Exception {
        Field f = ConfigUpgrader.class.getDeclaredField("KNOWN_BLOCKS");
        f.setAccessible(true);
        return (List<String>) f.get(null);
    }

    private String shippedConfig() throws IOException {
        try (InputStream in = getClass().getResourceAsStream("/config.yml")) {
            if (in == null) throw new IOException("config.yml missing from resources");
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
