package de.empireblocks.viewDistanceTweaks.config;

import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A fresh install and an upgraded one have to behave identically.
 *
 * Every option exists twice: as a value in the shipped config.yml, and as the fallback in
 * VdtConfig.load(). A fresh install gets the file and reads the former; an upgraded install
 * runs on the latter for anything its file predates. If the two ever disagree, the same
 * plugin quietly does two different things depending on when the server was set up - and
 * nothing anywhere would say so.
 *
 * The config upgrader leans on this too. It can restore an option somebody deliberately
 * deleted, which is only harmless for as long as restoring it writes the value that was
 * already in effect.
 */
class ShippedDefaultsParityTest {

    /** Loads the shipped config the way the plugin does, then reads it through VdtConfig. */
    private VdtConfig loadShipped() throws Exception {
        try (InputStream in = getClass().getClassLoader().getResourceAsStream("config.yml")) {
            assertNotNull(in, "config.yml is not on the test classpath");
            YamlConfiguration yaml = YamlConfiguration.loadConfiguration(
                    new InputStreamReader(in, StandardCharsets.UTF_8));
            VdtConfig config = new VdtConfig();
            config.load(yaml, Logger.getLogger("ShippedDefaultsParityTest"));
            return config;
        }
    }

    @Test
    @DisplayName("the shipped config.yml produces the same settings as an empty one")
    void shippedFileMatchesTheCodeDefaults() throws Exception {
        VdtConfig fromFile  = loadShipped();
        VdtConfig fromEmpty = new VdtConfig();
        // An empty document sends every read to its code fallback, which is exactly the
        // state an upgraded server is in for any option its file does not mention.
        fromEmpty.load(new YamlConfiguration(), Logger.getLogger("ShippedDefaultsParityTest"));

        List<String> drifted = new ArrayList<>();
        for (Field field : VdtConfig.class.getDeclaredFields()) {
            if (java.lang.reflect.Modifier.isStatic(field.getModifiers())) continue;
            field.setAccessible(true);
            Object a = field.get(fromFile), b = field.get(fromEmpty);
            // The version marker is meant to differ: an absent one means "version 1", while
            // the shipped file states the current version.
            if (field.getName().equals("worldSettingsMap") || field.getName().equals("profiles")) continue;
            if (a == null ? b != null : !a.equals(b)) {
                drifted.add("\n  " + field.getName() + "\n    config.yml: " + a + "\n    code      : " + b);
            }
        }
        assertTrue(drifted.isEmpty(),
                "the shipped config.yml and the code fallbacks disagree, so a fresh install "
                        + "behaves differently from an upgraded one:" + String.join("", drifted));
    }

    @Test
    @DisplayName("the shipped world-settings default matches the code's WorldSettings")
    void shippedWorldDefaultsMatchTheCode() throws Exception {
        WorldSettings fromFile = loadShipped().getSettings("default");
        WorldSettings fromCode = new WorldSettings();

        assertEquals(fromCode.minSimDistance, fromFile.minSimDistance);
        assertEquals(fromCode.maxSimDistance, fromFile.maxSimDistance);
        assertEquals(fromCode.minViewDistance, fromFile.minViewDistance);
        assertEquals(fromCode.maxViewDistance, fromFile.maxViewDistance);
        assertEquals(fromCode.excludeSimulation, fromFile.excludeSimulation);
        assertEquals(fromCode.excludeView, fromFile.excludeView);
        assertEquals(fromCode.chunkWeight, fromFile.chunkWeight);
        assertEquals(fromCode.neverReduceBelowPlayers, fromFile.neverReduceBelowPlayers);
        assertEquals(fromCode.priorityWorld, fromFile.priorityWorld);
    }
}
