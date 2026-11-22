package de.empireblocks.viewDistanceTweaks.engine;

import de.empireblocks.viewDistanceTweaks.config.VdtConfig;
import de.empireblocks.viewDistanceTweaks.util.SchedulerAdapter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class MinIncreaseStepTest {

    private VdtConfig config;
    private DistanceEngine engine;

    @BeforeEach
    void setUp() {
        config = new VdtConfig();
        config.autoUpdateAcceptedTypes = List.of("release");
        config.complexityWeights = new HashMap<>();
        config.maxIncreaseStep = 2;
        engine = new DistanceEngine(null, config, new MsptTracker(config), new SchedulerAdapter(null));
    }

    @Test
    @DisplayName("default 1 applies every increase")
    void defaultAppliesEverything() {
        config.minIncreaseStep = 1;
        assertEquals(13, engine.holdSmallIncrease(12, 13, 16));
    }

    @Test
    @DisplayName("a +1 is held back with min 2, a +2 goes through")
    void smallIncreaseIsHeld() {
        config.minIncreaseStep = 2;
        assertEquals(12, engine.holdSmallIncrease(12, 13, 16));
        assertEquals(14, engine.holdSmallIncrease(12, 14, 16));
    }

    @Test
    @DisplayName("a small step that reaches the world maximum is still applied")
    void maximumIsReachable() {
        config.minIncreaseStep = 2;
        assertEquals(16, engine.holdSmallIncrease(15, 16, 16));
    }

    @Test
    @DisplayName("decreases and unchanged targets are never touched")
    void decreasesUntouched() {
        config.minIncreaseStep = 2;
        assertEquals(11, engine.holdSmallIncrease(12, 11, 16));
        assertEquals(12, engine.holdSmallIncrease(12, 12, 16));
    }

    @Test
    @DisplayName("a minimum above max-increase-step counts as max-increase-step")
    void minAboveMaxIsCapped() {
        config.minIncreaseStep = 5;
        config.maxIncreaseStep = 2;
        assertEquals(12, engine.holdSmallIncrease(12, 13, 16));
        assertEquals(14, engine.holdSmallIncrease(12, 14, 16));
    }
}
