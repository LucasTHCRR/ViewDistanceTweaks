package de.empireblocks.viewDistanceTweaks;

import de.empireblocks.viewDistanceTweaks.config.VdtConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A profile switch that fails must leave the running profile alone.
 *
 * applyProfile() tore the overlay down - restoring every profile-writable field to what
 * config.yml said and clearing both hard caps - and only then looked the name up. A
 * mistyped /vdt profile therefore reverted the profile that was running and answered
 * "unknown profile", so the command reported having done nothing while it had just dropped
 * every value the active profile set. activeProfile still named it, which meant /vdt status
 * went on reporting a profile that was no longer in effect until someone reloaded.
 */
class ProfileOverlayTest {

    private VdtConfig config;
    private final Logger logger = Logger.getLogger("test");

    @BeforeEach
    void setUp() {
        config = new VdtConfig();

        // Stand in for what load() would have parsed, then snapshot it as the profile base
        // the way load() does at its end.
        config.decreaseMsptThreshold = 47.0;
        config.maxDecreaseStep = 1;
        config.globalTickingChunkTarget = 10000;
        snapshotBase();

        Map<String, Object> event = new LinkedHashMap<>();
        event.put("decrease-mspt-threshold", 35.0);
        event.put("max-decrease-step", 4);
        event.put("max-view-distance-cap", 8);
        config.profiles = new LinkedHashMap<>();
        config.profiles.put("event-mode", event);
    }

    /** snapshotProfileBase() is private and only called from load(), which needs a server. */
    private void snapshotBase() {
        try {
            var m = VdtConfig.class.getDeclaredMethod("snapshotProfileBase");
            m.setAccessible(true);
            m.invoke(config);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    @DisplayName("an unknown profile name leaves the active overlay untouched")
    void unknownProfileKeepsTheActiveOverlay() {
        assertTrue(config.applyProfile("event-mode", logger), "the profile exists");
        assertEquals(35.0, config.decreaseMsptThreshold, "overlay is in effect");
        assertEquals(4, config.maxDecreaseStep);
        assertEquals(8, config.profileMaxViewCap);

        assertFalse(config.applyProfile("evnt-mode", logger), "a typo is rejected");

        // Every one of these was reverted before the name was even looked up.
        assertEquals("event-mode", config.activeProfile,
                "the running profile is still the one /vdt status reports");
        assertEquals(35.0, config.decreaseMsptThreshold,
                "a rejected switch must not revert the running profile's thresholds");
        assertEquals(4, config.maxDecreaseStep,
                "a rejected switch must not revert the running profile's step size");
        assertEquals(8, config.profileMaxViewCap,
                "a rejected switch must not drop the running profile's hard cap");
    }

    @Test
    @DisplayName("switching to normal still undoes everything a profile set")
    void normalRestoresTheBase() {
        assertTrue(config.applyProfile("event-mode", logger));
        assertTrue(config.applyProfile("normal", logger));

        assertEquals("normal", config.activeProfile);
        assertEquals(47.0, config.decreaseMsptThreshold);
        assertEquals(1, config.maxDecreaseStep);
        assertEquals(-1, config.profileMaxViewCap, "the hard cap is lifted again");
    }

    @Test
    @DisplayName("switching between two profiles does not carry the first one's values over")
    void switchingProfilesIsStateless() {
        Map<String, Object> night = new LinkedHashMap<>();
        night.put("decrease-mspt-threshold", 40.0);
        config.profiles.put("night-mode", night);

        assertTrue(config.applyProfile("event-mode", logger));
        assertTrue(config.applyProfile("night-mode", logger));

        assertEquals(40.0, config.decreaseMsptThreshold, "night-mode's own value");
        assertEquals(1, config.maxDecreaseStep,
                "event-mode's step size is not inherited by a profile that never mentions it");
        assertEquals(-1, config.profileMaxViewCap,
                "event-mode's hard cap is not inherited either");
    }
}
