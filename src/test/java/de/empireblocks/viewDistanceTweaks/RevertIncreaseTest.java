package de.empireblocks.viewDistanceTweaks;

import de.empireblocks.viewDistanceTweaks.config.VdtConfig;
import de.empireblocks.viewDistanceTweaks.config.WorldSettings;
import de.empireblocks.viewDistanceTweaks.engine.DistanceEngine;
import de.empireblocks.viewDistanceTweaks.engine.MsptTracker;
import de.empireblocks.viewDistanceTweaks.util.SchedulerAdapter;
import org.bukkit.World;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * revert-increase-if-overloaded: roll a just-applied increase straight back when the very
 * next check finds the server overloaded, instead of crawling down through the normal
 * decrease delay.
 *
 * This had no coverage at all, and it resists testing on a running server: the state it acts
 * on lives for exactly one check, so hitting it means changing a threshold inside a two-second
 * window. Three attempts on a live server missed it. It is worth pinning down anyway - the
 * feature exists to stop the "jump to max, then crawl back" loop, it has its own bStats
 * counter, and a silent failure would look exactly like the loop it prevents.
 */
class RevertIncreaseTest {

    /** A world that records what was pushed into it, like DistanceRangeTest's. */
    private static final class RecordingWorld {
        int sim = 8, view = 10;

        World proxy() {
            return (World) Proxy.newProxyInstance(
                    World.class.getClassLoader(), new Class<?>[]{World.class},
                    (p, m, args) -> switch (m.getName()) {
                        case "getName"               -> "world";
                        case "getSimulationDistance" -> sim;
                        case "getViewDistance"       -> view;
                        case "getPlayers"            -> Collections.emptyList();
                        case "setSimulationDistance" -> { sim = (int) args[0]; yield null; }
                        case "setViewDistance"       -> { view = (int) args[0]; yield null; }
                        case "hashCode" -> 1;
                        case "equals"   -> p == args[0];
                        case "toString" -> "World[world]";
                        default -> throw new UnsupportedOperationException(
                                "test stub has no answer for World." + m.getName());
                    });
        }
    }

    private VdtConfig config;
    private DistanceEngine engine;

    @BeforeEach
    void setUp() {
        config = new VdtConfig();
        config.autoUpdateAcceptedTypes = List.of("release");
        config.complexityWeights = new HashMap<>();
        config.adjustmentMode = "reactive";
        config.revertIncreaseIfOverloaded = true;
        config.decreaseMsptThreshold = 47.0;
        config.increaseMsptThreshold = 40.0;
        config.worldSettingsMap.put("world", new WorldSettings());
        engine = new DistanceEngine(null, config, new MsptTracker(config), new SchedulerAdapter(null));
    }

    /** Pretend the previous check raised this world from {@code sim}/{@code view}. */
    @SuppressWarnings("unchecked")
    private void pretendJustIncreasedFrom(int sim, int view) throws Exception {
        Field f = DistanceEngine.class.getDeclaredField("pendingIncreaseRevert");
        f.setAccessible(true);
        ((Map<String, int[]>) f.get(engine)).put("world", new int[]{sim, view});
    }

    @SuppressWarnings("unchecked")
    private boolean revertStillPending() throws Exception {
        Field f = DistanceEngine.class.getDeclaredField("pendingIncreaseRevert");
        f.setAccessible(true);
        return ((Map<String, int[]>) f.get(engine)).containsKey("world");
    }

    private void setCachedMspt(double mspt) throws Exception {
        Field f = DistanceEngine.class.getDeclaredField("cachedMspt");
        f.setAccessible(true);
        f.setDouble(engine, mspt);
    }

    private void runCheck(World world) throws Exception {
        Method checkWorld = DistanceEngine.class.getDeclaredMethod(
                "checkWorld", World.class, WorldSettings.class);
        checkWorld.setAccessible(true);
        checkWorld.invoke(engine, world, config.getSettings("world"));
    }

    @Test
    @DisplayName("an increase that immediately hurt is rolled straight back")
    void overloadedRightAfterAnIncreaseReverts() throws Exception {
        RecordingWorld world = new RecordingWorld();
        world.sim = 10; world.view = 12;          // where the increase landed
        pretendJustIncreasedFrom(8, 10);          // where it came from

        setCachedMspt(60.0);                      // well past the decrease threshold
        runCheck(world.proxy());

        assertEquals(8, world.sim, "simulation distance should be back where it was");
        assertEquals(10, world.view, "view distance should be back where it was");
        assertFalse(revertStillPending(), "the pending revert must be consumed");
        assertEquals(1, engine.getAndResetRevertEventCount(), "the bStats counter should have ticked");
    }

    @Test
    @DisplayName("an increase that did no harm is left alone")
    void healthyAfterAnIncreaseDoesNotRevert() throws Exception {
        RecordingWorld world = new RecordingWorld();
        world.sim = 10; world.view = 12;
        pretendJustIncreasedFrom(8, 10);

        setCachedMspt(5.0);                       // comfortably under the threshold
        runCheck(world.proxy());

        assertTrue(world.sim >= 10, "a healthy server must not undo its own increase, got " + world.sim);
        assertFalse(revertStillPending(),
                "the pending revert is consumed either way - it is only valid for one check");
        assertEquals(0, engine.getAndResetRevertEventCount());
    }

    @Test
    @DisplayName("with the feature off, nothing is rolled back")
    void disabledFeatureDoesNotRevert() throws Exception {
        config.revertIncreaseIfOverloaded = false;
        RecordingWorld world = new RecordingWorld();
        world.sim = 10; world.view = 12;
        pretendJustIncreasedFrom(8, 10);

        setCachedMspt(60.0);
        runCheck(world.proxy());

        assertEquals(0, engine.getAndResetRevertEventCount());
    }
}
