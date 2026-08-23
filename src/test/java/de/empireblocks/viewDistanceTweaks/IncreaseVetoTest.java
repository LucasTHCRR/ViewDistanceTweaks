package de.empireblocks.viewDistanceTweaks;

import de.empireblocks.viewDistanceTweaks.config.VdtConfig;
import de.empireblocks.viewDistanceTweaks.engine.DistanceEngine;
import de.empireblocks.viewDistanceTweaks.engine.MsptTracker;
import de.empireblocks.viewDistanceTweaks.util.SchedulerAdapter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The three vetoes that forbid an increase must answer the same way for the engine and for
 * the /vdt simulate preview.
 *
 * They used to be three inline conditions in checkWorld(), of which only the variance one
 * had a counterpart in computePlan(). A server whose free heap sat under min-free-percent
 * was therefore told by /vdt simulate that an increase "would apply now", every cycle,
 * while the engine refused it — the preview contradicting the thing it previews. Both call
 * increaseVeto() now, so a veto added to one side cannot go missing on the other.
 */
class IncreaseVetoTest {

    private VdtConfig config;
    private DistanceEngine engine;
    private Method increaseVeto;

    @BeforeEach
    void setUp() throws Exception {
        config = new VdtConfig();
        config.autoUpdateAcceptedTypes = List.of("release");
        config.complexityWeights = new HashMap<>();
        config.msptVarianceBlockIncrease = true;
        config.memorySafeguardEnabled = true;
        config.memoryMinFreePercent = 15.0;
        config.chunkGenLockIncrease = true;
        config.chunkGenSafeguardEnabled = true;
        config.chunkGenPerSecondThreshold = 15;

        // plugin may be null: none of the paths below dereference it.
        engine = new DistanceEngine(null, config, new MsptTracker(config), new SchedulerAdapter(null));
        increaseVeto = DistanceEngine.class.getDeclaredMethod(
                "increaseVeto", String.class, boolean.class, boolean.class, boolean.class);
        increaseVeto.setAccessible(true);
    }

    /** @param variance whether the cycle is being treated as variance-overloaded */
    private String veto(boolean variance, boolean anyIncrease, boolean anyDecrease) throws Exception {
        return (String) increaseVeto.invoke(engine, "world", variance, anyIncrease, anyDecrease);
    }

    /** Free heap is cached once per global refresh; set it directly rather than filling one. */
    private void freeHeap(double percent) throws Exception {
        Field f = DistanceEngine.class.getDeclaredField("cachedFreeMemoryPercent");
        f.setAccessible(true);
        f.setDouble(engine, percent);
    }

    @Test
    @DisplayName("nothing vetoes a cycle that is not trying to grow")
    void quietCycleIsNeverVetoed() throws Exception {
        freeHeap(2.0); // every veto condition below is armed
        assertNull(veto(true, false, false), "no change at all must not produce a veto");
        assertNull(veto(true, false, true),  "a pure decrease must never be vetoed");
        // Sim up, view down: classified as a decrease, so giving distance back stays possible
        // even while the server is in the state that forbids growth.
        assertNull(veto(true, true, true),   "a mixed cycle counts as a decrease and must pass");
    }

    @Test
    @DisplayName("high MSPT variance vetoes an increase, and only while block-increase is on")
    void varianceVetoesIncrease() throws Exception {
        freeHeap(90.0);
        assertNotNull(veto(true, true, false));
        assertTrue(veto(true, true, false).contains("variance"));

        config.msptVarianceBlockIncrease = false;
        assertNull(veto(true, true, false), "variance must not veto when block-increase is off");
    }

    @Test
    @DisplayName("free heap below min-free-percent vetoes an increase — the case /vdt simulate missed")
    void memorySafeguardVetoesIncrease() throws Exception {
        freeHeap(10.0); // below the 15% floor
        String reason = veto(false, true, false);
        assertNotNull(reason, "the memory safeguard must veto growth on a tight heap");
        assertTrue(reason.contains("memory safeguard"), reason);

        freeHeap(40.0);
        assertNull(veto(false, true, false), "a healthy heap must not veto anything");

        freeHeap(10.0);
        config.memorySafeguardEnabled = false;
        assertNull(veto(false, true, false), "a disabled safeguard must not veto");
    }

    @Test
    @DisplayName("active terrain generation vetoes an increase while lock-increase-during-gen is on")
    void chunkGenerationVetoesIncrease() throws Exception {
        freeHeap(90.0);
        assertNull(veto(false, true, false), "an idle world must not be vetoed");

        // Push the world past chunks-per-second-threshold through the tracker's own path.
        setRate("world", config.chunkGenPerSecondThreshold);
        String reason = veto(false, true, false);
        assertNotNull(reason, "generating terrain must veto growth");
        assertTrue(reason.contains("terrain"), reason);

        config.chunkGenLockIncrease = false;
        assertNull(veto(false, true, false), "the lock must not apply when switched off");
    }

    @Test
    @DisplayName("memory is reported ahead of terrain generation, the more serious of the two")
    void vetoOrderPutsMemoryFirst() throws Exception {
        freeHeap(1.0);
        setRate("world", 100);
        assertTrue(veto(false, true, false).contains("memory safeguard"));
    }

    /** Publishes a per-second generation rate through ChunkGenTracker's own field. */
    @SuppressWarnings("unchecked")
    private void setRate(String world, int rate) throws Exception {
        Object tracker = engine.chunkGenTracker();
        Field f = tracker.getClass().getDeclaredField("lastRate");
        f.setAccessible(true);
        ((java.util.Map<String, Integer>) f.get(tracker)).put(world, rate);
        assertEquals(rate, engine.chunkGenTracker().getRate(world));
    }
}
