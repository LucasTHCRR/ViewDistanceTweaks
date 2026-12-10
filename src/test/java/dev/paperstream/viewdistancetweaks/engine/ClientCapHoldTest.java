package dev.paperstream.viewdistancetweaks.engine;

import dev.paperstream.viewdistancetweaks.config.VdtConfig;
import dev.paperstream.viewdistancetweaks.util.SchedulerAdapter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Die Client-View-Cap darf wegen eines kurzen Besuchers weder steigen noch sofort fallen. */
class ClientCapHoldTest {

    private static final long MIN = 60_000_000_000L;
    private DistanceEngine engine;

    @BeforeEach
    void setUp() {
        VdtConfig config = new VdtConfig();
        config.autoUpdateAcceptedTypes = List.of("release");
        config.complexityWeights = new HashMap<>();
        engine = new DistanceEngine(null, config, new MsptTracker(config), new SchedulerAdapter(null));
    }

    @Test
    @DisplayName("a visitor with a higher client setting for one minute does not lift the cap")
    void shortVisitorDoesNotLiftCap() {
        assertEquals(12, engine.heldClientViewDistance("nether", 12, 0));
        assertEquals(12, engine.heldClientViewDistance("nether", 16, 1 * MIN));
        assertEquals(12, engine.heldClientViewDistance("nether", 16, 2 * MIN));
        assertEquals(12, engine.heldClientViewDistance("nether", 12, 3 * MIN));
        assertEquals(12, engine.heldClientViewDistance("nether", 12, 10 * MIN));
    }

    @Test
    @DisplayName("a higher setting that stays for the whole hold time lifts the cap")
    void longVisitorLiftsCap() {
        assertEquals(12, engine.heldClientViewDistance("nether", 12, 0));
        assertEquals(12, engine.heldClientViewDistance("nether", 16, 1 * MIN));
        assertEquals(12, engine.heldClientViewDistance("nether", 16, 3 * MIN));
        assertEquals(16, engine.heldClientViewDistance("nether", 16, 4 * MIN));
    }

    @Test
    @DisplayName("a lower setting is only taken over after the hold time")
    void lowerSettingWaitsForHold() {
        assertEquals(16, engine.heldClientViewDistance("w", 16, 0));
        assertEquals(16, engine.heldClientViewDistance("w", 10, 2 * MIN));
        assertEquals(10, engine.heldClientViewDistance("w", 10, 4 * MIN));
    }

    @Test
    @DisplayName("an empty world reports no cap")
    void emptyWorld() {
        assertEquals(0, engine.heldClientViewDistance("w", 0, 0));
    }
}
