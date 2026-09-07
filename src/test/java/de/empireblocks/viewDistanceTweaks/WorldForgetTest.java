package de.empireblocks.viewDistanceTweaks;

import de.empireblocks.viewDistanceTweaks.config.VdtConfig;
import de.empireblocks.viewDistanceTweaks.engine.ChunkGenTracker;
import de.empireblocks.viewDistanceTweaks.engine.ComplexityWeigher;
import de.empireblocks.viewDistanceTweaks.engine.DistanceEngine;
import de.empireblocks.viewDistanceTweaks.engine.MsptTracker;
import de.empireblocks.viewDistanceTweaks.util.SchedulerAdapter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Everything keyed by world name has to be dropped when the world goes.
 *
 * DistanceEngine#forgetWorld() exists for servers that create and discard worlds at
 * runtime - minigame arenas, per-player plots - and cleared its own six maps. The
 * complexity weigher keeps two more of exactly the same kind, keyed the same way, and
 * nobody told it. Each entry is tiny; what makes it a leak is that nothing bounded it.
 *
 * The chunk-generation tracker keeps two more again, and was missed by both rounds.
 */
class WorldForgetTest {

    @SuppressWarnings("unchecked")
    private Map<String, ?> map(ComplexityWeigher weigher, String field) throws Exception {
        Field f = ComplexityWeigher.class.getDeclaredField(field);
        f.setAccessible(true);
        return (Map<String, ?>) f.get(weigher);
    }

    @SuppressWarnings("unchecked")
    private Map<String, ?> map(ChunkGenTracker tracker, String field) throws Exception {
        Field f = ChunkGenTracker.class.getDeclaredField(field);
        f.setAccessible(true);
        return (Map<String, ?>) f.get(tracker);
    }

    @Test
    @DisplayName("unloading a world clears its complexity sample too")
    void forgetWorldClearsTheComplexityWeigher() throws Exception {
        VdtConfig config = new VdtConfig();
        // Without this multiplierFor() short-circuits to 1.0 and cannot tell a forgotten
        // world from a remembered one - the test would pass either way.
        config.complexityWeightingEnabled = true;

        DistanceEngine engine = new DistanceEngine(null, config, new MsptTracker(config),
                new SchedulerAdapter(null));
        ComplexityWeigher weigher = engine.complexityWeigher();

        // What a refresh over a loaded arena leaves behind.
        ((Map<String, Double>) map(weigher, "multipliers")).put("arena", 2.5);
        ((Map<String, Integer>) map(weigher, "sampleCursor")).put("arena", 17);
        assertEquals(2.5, weigher.multiplierFor("arena"), "the sample is there to begin with");

        engine.forgetWorld("arena");

        assertEquals(1.0, weigher.multiplierFor("arena"),
                "a world that is gone has no measured cost");
        assertFalse(map(weigher, "multipliers").containsKey("arena"),
                "the multiplier entry outlived the world it describes");
        assertFalse(map(weigher, "sampleCursor").containsKey("arena"),
                "the round-robin cursor outlived the world it walks");
    }

    @Test
    @DisplayName("unloading a world clears its chunk-generation counters too")
    void forgetWorldClearsTheChunkGenTracker() throws Exception {
        VdtConfig config = new VdtConfig();
        config.chunkGenSafeguardEnabled = true;

        DistanceEngine engine = new DistanceEngine(null, config, new MsptTracker(config),
                new SchedulerAdapter(null));
        ChunkGenTracker tracker = engine.chunkGenTracker();

        // What a world that generated terrain leaves behind: a running count for the
        // current second, and the rate published for the one before it.
        ((Map<String, AtomicInteger>) map(tracker, "currentWindow")).put("arena", new AtomicInteger(4));
        ((Map<String, Integer>) map(tracker, "lastRate")).put("arena", 9);
        assertEquals(9, tracker.getRate("arena"), "the rate is there to begin with");

        engine.forgetWorld("arena");

        assertEquals(0, tracker.getRate("arena"), "a world that is gone generates nothing");
        assertFalse(map(tracker, "currentWindow").containsKey("arena"),
                "the running count outlived the world it counts for");
        assertFalse(map(tracker, "lastRate").containsKey("arena"),
                "the published rate outlived the world it describes");
    }
}
