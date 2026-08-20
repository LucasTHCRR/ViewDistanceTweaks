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

import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The range Minecraft accepts for a world's view and simulation distance.
 *
 * Reported from a live server: {@code /vdt viewdistance 53} threw out of
 * World#setViewDistance. The command checked only the lower bound, and because the override
 * is registered before it is applied, the rejected value stayed in the map and the check
 * cycle threw on it again every time — which stops tick() and with it the whole engine, not
 * just the one change.
 */
class DistanceRangeTest {

    /** Records what the engine tried to push into the world, and enforces Bukkit's range. */
    private static final class RecordingWorld {
        int sim = 8, view = 10;
        boolean rejected = false;

        World proxy() {
            return (World) Proxy.newProxyInstance(
                    World.class.getClassLoader(), new Class<?>[]{World.class},
                    (p, m, args) -> switch (m.getName()) {
                        case "getName"               -> "world";
                        case "getSimulationDistance" -> sim;
                        case "getViewDistance"       -> view;
                        case "getPlayers"            -> Collections.emptyList();
                        // Same guard CraftWorld applies; the test fails loudly rather than
                        // silently accepting what a real server would refuse.
                        case "setSimulationDistance" -> {
                            int v = (int) args[0];
                            if (v < 2 || v > 32) { rejected = true;
                                throw new IllegalArgumentException("Simulation distance " + v + " is out of range of [2, 32]"); }
                            sim = v; yield null;
                        }
                        case "setViewDistance" -> {
                            int v = (int) args[0];
                            if (v < 2 || v > 32) { rejected = true;
                                throw new IllegalArgumentException("View distance " + v + " is out of range of [2, 32]"); }
                            view = v; yield null;
                        }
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
        WorldSettings ws = new WorldSettings();
        config.worldSettingsMap.put("world", ws);
        engine = new DistanceEngine(null, config, new MsptTracker(config), new SchedulerAdapter(null));
    }

    @Test
    @DisplayName("an out-of-range distance is clamped instead of thrown back out of tick()")
    void applyDistancesNeverExceedsBukkitsRange() {
        RecordingWorld world = new RecordingWorld();

        // 53 is the value from the report.
        assertDoesNotThrow(() -> engine.applyDistances(world.proxy(), 8, 53, false, "test"),
                "a throw here escapes checkWorld() and tick(), stopping the engine");
        assertTrue(world.view <= 32, "view distance must stay inside Bukkit's range, was " + world.view);

        assertDoesNotThrow(() -> engine.applyDistances(world.proxy(), 99, 99, false, "test"));
        assertDoesNotThrow(() -> engine.applyDistances(world.proxy(), -5, 0, false, "test"));

        assertEquals(false, world.rejected, "the world setter was handed a value it refuses");
        assertTrue(world.sim  >= 2 && world.sim  <= 32, "sim out of range: "  + world.sim);
        assertTrue(world.view >= 2 && world.view <= 32, "view out of range: " + world.view);
    }

    @Test
    @DisplayName("config values above the range are clamped at load, not passed on")
    void configDistancesAreClamped() throws Exception {
        // Mirrors what a typo in config.yml produces: the same crash, entered by a
        // different door than the command.
        var clamp = VdtConfig.class.getDeclaredMethod("clampDistance", int.class);
        clamp.setAccessible(true);
        assertEquals(32, (int) clamp.invoke(null, 53));
        assertEquals(32, (int) clamp.invoke(null, 1000));
        assertEquals(2,  (int) clamp.invoke(null, 0));
        assertEquals(2,  (int) clamp.invoke(null, -7));
        assertEquals(16, (int) clamp.invoke(null, 16), "values inside the range stay untouched");
    }
}
