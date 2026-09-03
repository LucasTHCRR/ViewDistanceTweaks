package de.empireblocks.viewDistanceTweaks;

import de.empireblocks.viewDistanceTweaks.integration.VdtPlaceholderExpansion;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * The PlaceholderAPI expansion must not name somebody else as the author.
 *
 * getAuthor() answered "EmpireBlocks" - the package name, not the person - while plugin.yml
 * names LucasTHCR, and /papi info viewdistancetweaks prints the former. Two places carrying
 * the same fact is how they drift, so they are compared here rather than trusted.
 */
class PlaceholderAuthorTest {

    @Test
    @DisplayName("the expansion reports the author plugin.yml names")
    void expansionAuthorMatchesPluginYml() throws Exception {
        String declared;
        try (InputStream in = getClass().getClassLoader().getResourceAsStream("plugin.yml")) {
            assertNotNull(in, "plugin.yml is not on the test classpath");
            declared = YamlConfiguration
                    .loadConfiguration(new InputStreamReader(in, StandardCharsets.UTF_8))
                    .getString("author");
        }
        assertNotNull(declared, "plugin.yml declares no author");

        // Nothing in getAuthor() touches the constructor arguments.
        String reported = new VdtPlaceholderExpansion(null, null, null, null).getAuthor();
        assertEquals(declared, reported,
                "/papi info would credit '" + reported + "' while plugin.yml says '" + declared + "'");
    }
}
