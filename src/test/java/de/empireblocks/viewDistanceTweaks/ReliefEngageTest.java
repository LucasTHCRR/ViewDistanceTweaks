package de.empireblocks.viewDistanceTweaks;

import de.empireblocks.viewDistanceTweaks.config.VdtConfig;
import de.empireblocks.viewDistanceTweaks.config.WorldSettings;
import de.empireblocks.viewDistanceTweaks.engine.DistanceEngine;
import de.empireblocks.viewDistanceTweaks.engine.EmergencyRelief;
import de.empireblocks.viewDistanceTweaks.engine.MsptTracker;
import de.empireblocks.viewDistanceTweaks.util.SchedulerAdapter;
import org.bukkit.World;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Emergency relief has to be able to engage while an increase is vetoed.
 *
 * It could not. The relief evaluation is the last statement of checkWorld(), and the veto
 * branch above it returned outright. In proactive mode a world pinned at its minimum still
 * computes a target above it - the chunk budget says it could afford more - so the cycle
 * counts as an increase, which the memory safeguard then refuses. That combination is
 * precisely what relief exists for: at the floor, still overloaded, nothing left to give
 * back. It was the one path that could never reach it, and on a server with a tight heap it
 * is the path taken every single cycle.
 *
 * {@link ReliefReleaseTest} covers the other half - that relief can always be lifted again.
 */
class ReliefEngageTest {

    private VdtConfig config;
    private DistanceEngine engine;
    private Method checkWorld;

    /** A Plugin that only has to answer getLogger(): relief logs when it engages. */
    private org.bukkit.plugin.Plugin loggingPlugin() {
        return (org.bukkit.plugin.Plugin) Proxy.newProxyInstance(
                org.bukkit.plugin.Plugin.class.getClassLoader(),
                new Class<?>[]{org.bukkit.plugin.Plugin.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getLogger" -> java.util.logging.Logger.getLogger("test");
                    case "hashCode"  -> 2;
                    case "equals"    -> p == a[0];
                    case "toString"  -> "TestPlugin";
                    default -> throw new UnsupportedOperationException("Plugin." + m.getName());
                });
    }

    @BeforeEach
    void setUp() throws Exception {
        config = new VdtConfig();
        config.adjustmentMode = "proactive";
        config.decreaseMsptThreshold = 47.0;
        config.increaseMsptThreshold = 30.0;
        config.maxIncreaseStep = 1;
        config.maxDecreaseStep = 1;
        config.globalTickingChunkTarget = 10000;
        config.globalNonTickingChunkTarget = 20000;
        config.emptyWorldTarget = "min";

        // The veto under test: free heap below the floor forbids any growth.
        config.memorySafeguardEnabled = true;
        config.memoryMinFreePercent = 15.0;

        config.reliefEnabled = true;
        config.reliefRecoverMspt = 30.0;
        // Neither measure is exercised here - engaging is what is being tested, and both
        // would need a world stub that answers weather and gamerule calls.
        config.reliefClearWeather = false;
        config.reliefFreezeTime = false;

        engine = new DistanceEngine(null, config, new MsptTracker(config), new SchedulerAdapter(null));

        // The engine was built with a null plugin, which relief dereferences when it logs.
        // Its field is typed as the Plugin interface, so a proxy fits.
        Field reliefPlugin = EmergencyRelief.class.getDeclaredField("plugin");
        reliefPlugin.setAccessible(true);
        reliefPlugin.set(engine.emergencyRelief(), loggingPlugin());

        // Stand in for a global refresh: a server over the decrease threshold with its heap
        // nearly full. checkWorld() reads both from the cached snapshot.
        set("cachedMspt", 60.0);
        set("cachedFreeMemoryPercent", 5.0);

        checkWorld = DistanceEngine.class.getDeclaredMethod("checkWorld", World.class, WorldSettings.class);
        checkWorld.setAccessible(true);
    }

    private void set(String field, double value) throws Exception {
        Field f = DistanceEngine.class.getDeclaredField(field);
        f.setAccessible(true);
        f.setDouble(engine, value);
    }

    @Test
    @DisplayName("a world at its floor engages relief even though the memory safeguard vetoes growth")
    void reliefEngagesBehindAnIncreaseVeto() throws Exception {
        WorldSettings ws = new WorldSettings();   // min sim 4, min view 6
        World world = BukkitStubs.world("world", ws.minSimDistance, ws.minViewDistance, 1);

        assertTrue(engine.isMemoryBlocking(), "the veto this test depends on is armed");

        checkWorld.invoke(engine, world, ws);

        assertTrue(engine.emergencyRelief().isActive("world"),
                "at the minimum and still overloaded, relief must engage even though the "
                        + "cycle was classified as a vetoed increase");
    }

    @Test
    @DisplayName("a world with room left to shrink does not engage relief")
    void reliefStaysOffAboveTheFloor() throws Exception {
        WorldSettings ws = new WorldSettings();
        World world = BukkitStubs.world("world", ws.minSimDistance + 2, ws.minViewDistance + 2, 1);

        checkWorld.invoke(engine, world, ws);

        assertFalse(engine.emergencyRelief().isActive("world"),
                "relief is a last resort - there is still distance to take away here");
    }
}
