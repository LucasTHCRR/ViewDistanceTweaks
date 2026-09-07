package de.empireblocks.viewDistanceTweaks;

import de.empireblocks.viewDistanceTweaks.config.VdtConfig;
import de.empireblocks.viewDistanceTweaks.engine.ComplexityWeigher;
import de.empireblocks.viewDistanceTweaks.integration.UpdateChecker;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Config parsing, profile overlays, version comparison and the chunk-sampling spiral. */
class ConfigAndUpdateTest {

    private static final Logger LOG = Logger.getLogger("vdt-test");

    private VdtConfig load(String yaml) throws Exception {
        YamlConfiguration cfg = new YamlConfiguration();
        cfg.loadFromString(yaml);
        VdtConfig config = new VdtConfig();
        config.load(cfg, LOG);
        return config;
    }

    // -------------------------------------------------------------------------
    // update-notify / update-checker
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("renaming update-checker to update-notify keeps old configs working")
    void updateKeyFallback() throws Exception {
        assertTrue(load("").updateCheckerEnabled, "a fresh config notifies by default");
        assertFalse(load("").autoUpdateEnabled, "auto-update is off by default");

        // The point of the fallback: someone who deliberately silenced notifications under
        // the old key must not have them switched back on by an update.
        assertFalse(load("update-checker: false").updateCheckerEnabled);
        assertFalse(load("update-notify: false").updateCheckerEnabled);
        assertTrue(load("update-notify: true\nupdate-checker: false").updateCheckerEnabled,
                "the new key wins when both are present");
        assertTrue(load("auto-update:\n  enabled: true").autoUpdateEnabled,
                "auto-update still works when switched back on");
    }

    @Test
    @DisplayName("version numbers compare numerically, so 2.10 sorts above 2.9")
    void versionComparison() {
        assertTrue(UpdateChecker.compareVersions("2.7.1-RELEASE", "2.7-RELEASE") > 0);
        assertTrue(UpdateChecker.compareVersions("2.7-RELEASE", "2.7.1-RELEASE") < 0);
        assertEquals(0, UpdateChecker.compareVersions("2.7.1-RELEASE", "2.7.1"),
                "a bare number and an explicit -RELEASE are the same version");

        // The numbers decide first, so a pre-release on a higher number still outranks the
        // release below it and reaches anyone who asked for alphas.
        assertTrue(UpdateChecker.compareVersions("2.11.0-ALPHA", "2.10.8-RELEASE") > 0);
        assertTrue(UpdateChecker.compareVersions("2.10.8-RELEASE", "2.11.0-ALPHA") < 0);
        assertEquals(0, UpdateChecker.compareVersions("2.7.0", "2.7"));
        // The case a plain string comparison gets wrong, which is why this exists.
        assertTrue(UpdateChecker.compareVersions("2.10-RELEASE", "2.9-RELEASE") > 0);
        assertTrue(UpdateChecker.compareVersions("3.0-RELEASE", "2.99.99") > 0);
        assertTrue(UpdateChecker.compareVersions("2.7.1", "10.0") < 0);
    }

    @Test
    @DisplayName("a finished release outranks the pre-release that carried the same number")
    void preReleaseRanksBelowItsRelease() {
        // The bug: these compared EQUAL, so a server running the alpha was never told the
        // finished version existed - no notification, and auto-update never staged it. It
        // also meant this project could not publish a stable under the number its own
        // pre-release already used, and had to burn a patch number to be seen at all.
        assertTrue(UpdateChecker.compareVersions("2.11.0-RELEASE", "2.11.0-ALPHA") > 0,
                "the release has to be visible to whoever is running the alpha");
        assertTrue(UpdateChecker.compareVersions("2.11.0-ALPHA", "2.11.0-RELEASE") < 0);
        assertTrue(UpdateChecker.compareVersions("2.11.0-RELEASE", "2.11.0-BETA") > 0);
        assertTrue(UpdateChecker.compareVersions("2.11.0-BETA", "2.11.0-ALPHA") > 0,
                "beta follows alpha");
        assertTrue(UpdateChecker.compareVersions("2.11.0-RC1", "2.11.0-BETA") > 0);
        assertTrue(UpdateChecker.compareVersions("2.11.0", "2.11.0-RC1") > 0,
                "a bare number is the finished thing, same as -RELEASE");
        assertTrue(UpdateChecker.compareVersions("1.0-SNAPSHOT", "1.0-RELEASE") < 0);

        // Never in the other direction: nothing here may make an older version look newer.
        assertTrue(UpdateChecker.compareVersions("2.10.8-RELEASE", "2.11.0-BETA") < 0);
        assertTrue(UpdateChecker.compareVersions("2.11.0-ALPHA", "2.11.1-ALPHA") < 0);
    }

    @Test
    @DisplayName("an unrecognised suffix ranks as a release, so no update is invented for it")
    void unknownSuffixIsNeverGuessedIntoAnUpdate() {
        // Withholding an update is recoverable; staging a jar that is not actually newer is
        // not. Anything the rank does not know keeps behaving exactly as it did before.
        assertEquals(0, UpdateChecker.compareVersions("1.4.0-FORK", "1.4.0-RELEASE"));
        assertEquals(0, UpdateChecker.compareVersions("1.4.0+build7", "1.4.0"),
                "build metadata carries no precedence");
        assertEquals(0, UpdateChecker.compareVersions("1.4.0-RELEASE+build7", "1.4.0-RELEASE"));
    }

    // -------------------------------------------------------------------------
    // Profiles
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("profiles are an overlay: switching and 'normal' both restore the base values")
    void profilesRestoreBaseValues() throws Exception {
        VdtConfig config = load("""
                decrease-mspt-threshold: 47.0
                reactive-mode-settings:
                  decrease-mspt-threshold: 47.0
                  increase-mspt-threshold: 40.0
                  max-increase-step: 1
                passed-checks-for-increase: 10
                """);

        Map<String, Object> event = new HashMap<>();
        event.put("decrease-mspt-threshold", 42.0);
        event.put("passed-checks-for-increase", 20);
        Map<String, Object> night = new HashMap<>();
        night.put("increase-mspt-threshold", 45.0);
        night.put("max-increase-step", 2);
        config.profiles = new HashMap<>();
        config.profiles.put("event-mode", event);
        config.profiles.put("night-mode", night);

        config.applyProfile("event-mode", LOG);
        assertEquals(42.0, config.decreaseMsptThreshold);
        assertEquals(20, config.passedChecksForIncrease);

        // Regression for 2.8.2: night-mode does not mention decrease-mspt-threshold, and
        // event-mode's value used to survive the switch.
        config.applyProfile("night-mode", LOG);
        assertEquals(47.0, config.decreaseMsptThreshold, "the previous profile must be cleared");
        assertEquals(10, config.passedChecksForIncrease, "the previous profile must be cleared");
        assertEquals(45.0, config.increaseMsptThreshold, "the new profile still applies");

        // "normal" used to reset only the two distance caps.
        config.applyProfile("normal", LOG);
        assertEquals(40.0, config.increaseMsptThreshold);
        assertEquals(1, config.maxIncreaseStep);
        assertEquals(47.0, config.decreaseMsptThreshold);
        assertEquals("normal", config.activeProfile);
    }

    // -------------------------------------------------------------------------
    // Chunk sampling spiral
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the sampling spiral covers a full square, not one half-plane")
    void spiralCoversAllQuadrants() throws Exception {
        Method spiral = ComplexityWeigher.class.getDeclaredMethod("spiralOffset", int.class);
        spiral.setAccessible(true);

        Set<List<Integer>> seen = new HashSet<>();
        boolean negativeX = false, negativeZ = false;
        for (int i = 0; i < 81; i++) {
            int[] offset = (int[]) spiral.invoke(null, i);
            seen.add(List.of(offset[0], offset[1]));
            if (offset[0] < 0) negativeX = true;
            if (offset[1] < 0) negativeZ = true;
        }

        assertEquals(81, seen.size(), "81 indices must produce 81 distinct chunks");
        // Regression: the old formula derived dz as ring - abs(dx), which is never negative,
        // so every sample landed on one side of the player.
        assertTrue(negativeZ, "must sample chunks behind the player as well");
        assertTrue(negativeX, "must sample chunks to both sides of the player");

        Set<List<Integer>> full = new HashSet<>();
        for (int x = -4; x <= 4; x++) for (int z = -4; z <= 4; z++) full.add(List.of(x, z));
        assertEquals(full, seen, "indices 0..80 must be exactly the 9x9 block around the player");
    }

    // -------------------------------------------------------------------------
    // Complexity weights
    // -------------------------------------------------------------------------

    /**
     * A missing key has to mean the documented default, not a disabled feature.
     *
     * complexity-weights was the one option in the plugin with no built-in fallback. With
     * the section absent the map stayed empty, so every chunk weighed the same, every
     * world's multiplier came out 1.0, and use-complexity-weighting ran and changed
     * nothing - reporting a tidy 1.00x in /vdt status --weight while doing so. Every
     * config.yml written before the block existed was in exactly that state.
     */
    @Test
    @DisplayName("an absent complexity-weights section falls back to the built-in weights")
    void absentComplexityWeightsUseTheDefaults() throws Exception {
        VdtConfig config = load("enabled: true");

        assertFalse(config.complexityWeights.isEmpty(),
                "no weights means every chunk weighs the same and the feature is inert");
        assertEquals(0.5, config.complexityWeights.get("HOPPER"));
        assertEquals(2.0, config.complexityWeights.get("SPAWNER"));
    }

    @Test
    @DisplayName("a section the admin emptied on purpose stays empty")
    void explicitlyEmptyComplexityWeightsAreRespected() throws Exception {
        // Absent is "I never said"; "{}" is an answer. Overriding the second would be the
        // plugin arguing with the person who wrote the file.
        VdtConfig config = load("proactive-mode-settings:\n  complexity-weights: {}");

        assertTrue(config.complexityWeights.isEmpty(),
                "an explicit empty map was replaced by the built-in one");
    }

    @Test
    @DisplayName("weights written in the file replace the built-in set rather than adding to it")
    void configuredComplexityWeightsWin() throws Exception {
        VdtConfig config = load("proactive-mode-settings:\n  complexity-weights:\n    HOPPER: 0.9");

        assertEquals(1, config.complexityWeights.size(),
                "the built-in weights must not be merged in behind the admin's back: "
                        + config.complexityWeights);
        assertEquals(0.9, config.complexityWeights.get("HOPPER"));
    }
}
