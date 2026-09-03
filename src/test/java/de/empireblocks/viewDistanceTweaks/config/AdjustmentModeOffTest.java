package de.empireblocks.viewDistanceTweaks.config;

import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.StringReader;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@code adjustment-mode: off} has to mean the off mode.
 *
 * YAML 1.1 resolves a bare {@code off} to the boolean false, so the documented spelling
 * arrived as a Boolean, became the string "false", failed validation and fell back to
 * "mixed" - while the warning named a value the admin had never typed. The entire mode was
 * unreachable unless somebody thought to quote it, and nothing in the documentation said to.
 *
 * Found by setting it on a live server and watching /vdt status keep reporting "mixed" while
 * distances carried on being adjusted.
 */
class AdjustmentModeOffTest {

    private static String modeFrom(String yaml) {
        YamlConfiguration cfg = YamlConfiguration.loadConfiguration(new StringReader(yaml));
        VdtConfig config = new VdtConfig();
        config.load(cfg, Logger.getLogger("AdjustmentModeOffTest"));
        return config.adjustmentMode;
    }

    @Test
    @DisplayName("unquoted off is the off mode, not a boolean")
    void unquotedOff() {
        assertEquals("off", modeFrom("adjustment-mode: off"));
    }

    @Test
    @DisplayName("quoted off works too")
    void quotedOff() {
        assertEquals("off", modeFrom("adjustment-mode: \"off\""));
    }

    @Test
    @DisplayName("the other modes are unaffected")
    void otherModes() {
        assertEquals("mixed", modeFrom("adjustment-mode: mixed"));
        assertEquals("proactive", modeFrom("adjustment-mode: proactive"));
        assertEquals("reactive", modeFrom("adjustment-mode: reactive"));
    }

    @Test
    @DisplayName("a missing or nonsensical value still falls back to mixed")
    void fallback() {
        assertEquals("mixed", modeFrom("something-else: 1"));
        assertEquals("mixed", modeFrom("adjustment-mode: nonsense"));
        // `on` reads as the boolean true and is not a mode; it must not silently become "off".
        assertEquals("mixed", modeFrom("adjustment-mode: on"));
    }
}
