package de.empireblocks.viewDistanceTweaks;

import de.empireblocks.viewDistanceTweaks.config.VdtConfig;
import de.empireblocks.viewDistanceTweaks.engine.DistanceEngine;
import org.bukkit.World;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A setting that does not survive until the next check has to be noticed and named.
 *
 * Reported from a live server: another plugin wrote the same worlds' view distance, so
 * every cycle read the foreign value as the status quo, wrote over it, logged an honest
 * change, and did it again 30 seconds later. Twenty worlds of that flooded the console and
 * made players reload chunks on a timer, and nothing in the log suggested the plugin was
 * being overruled rather than working normally.
 *
 * The engine is driven through applyDistances() directly rather than through tick(), which
 * would need a loaded server, an MSPT reading and a populated config to reach the same
 * branch - none of which say anything about the behaviour under test.
 */
class ContestedWorldTest {

    /** A World whose distances the test can change behind the engine's back. */
    private static World world(String name, int[] state) {
        UUID uid = UUID.randomUUID();
        return (World) Proxy.newProxyInstance(
                World.class.getClassLoader(), new Class<?>[]{World.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getName"                 -> name;
                    case "getUID"                  -> uid;
                    case "getSimulationDistance"   -> state[0];
                    case "getViewDistance"         -> state[1];
                    case "setSimulationDistance"   -> { state[0] = (int) args[0]; yield null; }
                    case "setViewDistance"         -> { state[1] = (int) args[0]; yield null; }
                    case "getPlayers"              -> java.util.List.of();
                    case "hashCode"                -> uid.hashCode();
                    case "equals"                  -> proxy == args[0];
                    case "toString"                -> "World[" + name + "]";
                    default -> throw new UnsupportedOperationException(
                            "test stub has no answer for World." + method.getName());
                });
    }

    private DistanceEngine engine() {
        VdtConfig config = new VdtConfig();
        config.logChanges = false;           // plugin is null here; the log path would NPE
        config.announceChangesInChat = false;
        return new DistanceEngine(null, config, new de.empireblocks.viewDistanceTweaks.engine.MsptTracker(config),
                new de.empireblocks.viewDistanceTweaks.util.SchedulerAdapter(null));
    }

    /** applyDistances(world, sim, view, log=false, reason) without the logging side effects. */
    private void apply(DistanceEngine engine, World world, int sim, int view) {
        engine.applyDistances(world, sim, view, false, "test");
    }

    @Test
    @DisplayName("a world whose value is overwritten every cycle is given up on and named")
    void repeatedOverwriteMarksTheWorld() {
        DistanceEngine engine = engine();
        int[] state = {4, 20};
        World world = world("bkrms_0", state);

        for (int cycle = 1; cycle <= 3; cycle++) {
            apply(engine, world, 4, 12);
            assertEquals(12, state[1], "the engine writes its value every cycle");
            assertFalse(engine.isContested("bkrms_0"),
                    "one or two overwrites are not evidence yet (cycle " + cycle + ")");
            state[1] = 20;                   // something else puts it back, as ClearLag did
        }

        apply(engine, world, 4, 12);

        assertTrue(engine.isContested("bkrms_0"),
                "three overwrites in a row is the pattern this exists to catch");
        assertArrayEquals(new int[]{4, 20}, engine.contestedValues("bkrms_0"),
                "the values that won have to be recorded, or the warning cannot name them");
    }

    @Test
    @DisplayName("a value that holds never marks the world, however many cycles run")
    void stableWorldIsNeverMarked() {
        DistanceEngine engine = engine();
        int[] state = {4, 20};
        World world = world("quiet", state);

        for (int i = 0; i < 10; i++) apply(engine, world, 4, 12);

        assertFalse(engine.isContested("quiet"), "nothing overwrote anything here");
        assertEquals(12, state[1]);
    }

    /**
     * The streak has to be consecutive. A world reload or an admin's own command is one
     * mismatch, and three of those spread over an evening are not a second plugin.
     */
    @Test
    @DisplayName("an occasional overwrite does not accumulate into a false positive")
    void isolatedOverwritesDoNotAccumulate() {
        DistanceEngine engine = engine();
        int[] state = {4, 20};
        World world = world("occasional", state);

        for (int i = 0; i < 5; i++) {
            apply(engine, world, 4, 12);
            state[1] = 20;                   // one interruption
            apply(engine, world, 4, 12);     // and it holds on the next pass
            apply(engine, world, 4, 12);
        }

        assertFalse(engine.isContested("occasional"),
                "a streak broken by a clean cycle must start over");
    }

    @Test
    @DisplayName("a reload resumes management of every world given up on")
    void reloadResumes() {
        DistanceEngine engine = engine();
        int[] state = {4, 20};
        World world = world("bkrms_1", state);
        for (int i = 0; i < 4; i++) { apply(engine, world, 4, 12); state[1] = 20; }
        assertTrue(engine.isContested("bkrms_1"));

        engine.clearContested();

        assertFalse(engine.isContested("bkrms_1"), "a reload is the operator saying: try again");
        apply(engine, world, 4, 12);
        assertEquals(12, state[1], "and the engine writes to it again");
    }

    @Test
    @DisplayName("a manual distance command outranks the engine giving up")
    void manualOverrideResumesOneWorld() {
        DistanceEngine engine = engine();
        int[] state = {4, 20};
        World world = world("bkrms_2", state);
        for (int i = 0; i < 4; i++) { apply(engine, world, 4, 12); state[1] = 20; }
        assertTrue(engine.isContested("bkrms_2"));

        engine.setTemporaryOverride("bkrms_2", 4, 10, Long.MAX_VALUE);

        assertFalse(engine.isContested("bkrms_2"),
                "an operator setting the world by hand is a deliberate instruction");
    }

    /**
     * Keyed by world name like every other per-world map here, and dropped with the world
     * for the same reason: a server that creates and discards worlds at runtime would
     * otherwise keep one entry per world for the lifetime of the process.
     */
    @Test
    @DisplayName("the bookkeeping is dropped along with the world")
    void forgetWorldClearsIt() {
        DistanceEngine engine = engine();
        int[] state = {4, 20};
        World world = world("worldeditregentempworld", state);
        for (int i = 0; i < 4; i++) { apply(engine, world, 4, 12); state[1] = 20; }
        assertTrue(engine.isContested("worldeditregentempworld"));

        engine.forgetWorld("worldeditregentempworld");

        assertFalse(engine.isContested("worldeditregentempworld"));
    }
}
