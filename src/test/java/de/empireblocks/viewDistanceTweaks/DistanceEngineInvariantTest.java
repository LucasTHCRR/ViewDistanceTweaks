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

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Sweeps the real distance calculation across every mode, load level and option combination
 * and asserts the guarantees it is supposed to make.
 *
 * This exists because reading the code is not enough. The never-reduce-below-players bug
 * fixed in 2.8.2 - which drove a struggling server straight to maximum distance - survived
 * three careful reads and was found in minutes by exactly this kind of sweep.
 *
 * Inputs are restricted to states the engine can legitimately be in: current distances
 * already inside the configured min/max. Feeding out-of-range values only proves that
 * clamping into the allowed band ignores the step cap, which is correct behaviour.
 */
class DistanceEngineInvariantTest {

    private static final int MIN_SIM = 4, MAX_SIM = 12, MIN_VIEW = 6, MAX_VIEW = 16;

    private VdtConfig config;
    private DistanceEngine engine;
    private Method computeTarget;

    @BeforeEach
    void setUp() throws Exception {
        config = new VdtConfig();
        config.emptyWorldTarget = "min";
        config.autoUpdateAcceptedTypes = List.of("release");
        config.complexityWeights = new HashMap<>();
        config.increaseMsptThreshold = 40.0;
        config.decreaseMsptThreshold = 47.0;
        config.globalTickingChunkTarget = 5780;
        config.globalNonTickingChunkTarget = 6720;
        config.profileMaxSimCap = -1;
        config.profileMaxViewCap = -1;
        config.chunkGenEmergencyViewDistance = -1;

        // plugin may be null: the constructor stores it without dereferencing, and none of
        // the paths exercised here touch it.
        engine = new DistanceEngine(null, config, new MsptTracker(config), new SchedulerAdapter(null));
        computeTarget = DistanceEngine.class.getDeclaredMethod(
                "computeTarget", World.class, WorldSettings.class,
                int.class, int.class, double.class, boolean.class, double.class);
        computeTarget.setAccessible(true);
    }

    private WorldSettings settings(boolean neverReduceBelowPlayers) {
        WorldSettings ws = new WorldSettings();
        ws.minSimDistance = MIN_SIM;   ws.maxSimDistance = MAX_SIM;
        ws.minViewDistance = MIN_VIEW; ws.maxViewDistance = MAX_VIEW;
        ws.neverReduceBelowPlayers = neverReduceBelowPlayers;
        return ws;
    }

    private int[] target(World world, WorldSettings ws, int curSim, int curView,
                         double mspt, boolean variance) throws Exception {
        return (int[]) computeTarget.invoke(engine, world, ws, curSim, curView, mspt, variance, 1.0);
    }

    @Test
    @DisplayName("every computed target honours bounds, view>=sim, step caps and overload direction")
    void sweepHoldsAllInvariants() throws Exception {
        List<String> violations = new ArrayList<>();
        int checks = 0;

        for (String mode : new String[]{"proactive", "reactive", "mixed"})
        for (double mspt : new double[]{5, 20, 39, 46, 48, 70, 120})
        for (int players : new int[]{0, 1, 5, 40})
        for (int curSim = MIN_SIM; curSim <= MAX_SIM; curSim++)
        for (int curView = Math.max(MIN_VIEW, curSim); curView <= MAX_VIEW; curView++)
        for (int step : new int[]{1, 3})
        for (int flags = 0; flags < 8; flags++) {

            boolean prioritizeSim = (flags & 1) != 0;
            boolean neverBelow    = (flags & 2) != 0;
            boolean variance      = (flags & 4) != 0;

            config.adjustmentMode = mode;
            config.maxIncreaseStep = step;
            config.maxDecreaseStep = step;
            config.prioritizeSimulationDistance = prioritizeSim;

            WorldSettings ws = settings(neverBelow);
            World world = BukkitStubs.world("world", curSim, curView, players);
            int[] out = target(world, ws, curSim, curView, mspt, variance);
            int tSim = out[0], tView = out[1];
            checks++;

            String ctx = String.format("mode=%s mspt=%.0f players=%d cur=%d/%d step=%d "
                            + "prio=%b never=%b var=%b -> %d/%d",
                    mode, mspt, players, curSim, curView, step,
                    prioritizeSim, neverBelow, variance, tSim, tView);

            if (tSim < MIN_SIM || tSim > MAX_SIM)    violations.add("sim out of bounds: " + ctx);
            if (tView < MIN_VIEW || tView > MAX_VIEW) violations.add("view out of bounds: " + ctx);
            if (tView < tSim)                         violations.add("view < sim: " + ctx);
            if (tSim > curSim && tSim - curSim > step) violations.add("sim rose past step cap: " + ctx);
            if (tSim < curSim && curSim - tSim > step) violations.add("sim fell past step cap: " + ctx);
            if (tView > curView && tView - curView > step) violations.add("view rose past step cap: " + ctx);
            if (tView < curView && curView - tView > step) violations.add("view fell past step cap: " + ctx);

            // Proactive mode works purely from the chunk budget and ignores MSPT by design,
            // so only the MSPT-aware modes are held to this.
            if (!mode.equals("proactive") && players > 0 && mspt > config.decreaseMsptThreshold) {
                if (tSim > curSim)  violations.add("sim increased while overloaded: " + ctx);
                if (tView > curView) violations.add("view increased while overloaded: " + ctx);
            }

            // While overloaded with simulation distance still above its floor, view distance
            // must not be the value that shrinks.
            if (prioritizeSim && players > 0 && (mspt > config.decreaseMsptThreshold || variance)
                    && curSim > MIN_SIM && tView < curView) {
                violations.add("view shrank while sim had room: " + ctx);
            }
        }

        assertTrue(checks > 10_000, "sweep should cover a meaningful space, got " + checks);
        assertTrue(violations.isEmpty(),
                violations.size() + " invariant violations, first 5:\n  "
                        + String.join("\n  ", violations.subList(0, Math.min(5, violations.size()))));
    }

    @Test
    @DisplayName("never-reduce-below-players holds a floor but never forces an increase")
    void neverReduceBelowPlayersIsAFloorNotALift() throws Exception {
        config.adjustmentMode = "mixed";
        config.maxIncreaseStep = 1;
        config.maxDecreaseStep = 1;

        // Regression for 2.8.2: 20 players on a dying server used to jump from 4 to the
        // configured maximum in one cycle, ignoring both the step cap and the overload.
        World crowded = BukkitStubs.world("w", MIN_SIM, MIN_VIEW, 20);
        int[] lifted = target(crowded, settings(true), MIN_SIM, MIN_VIEW, 120.0, false);
        assertEquals(MIN_SIM, lifted[0], "must not raise simulation distance on an overloaded server");
        assertEquals(MIN_VIEW, lifted[1], "must not raise view distance on an overloaded server");

        // The documented purpose still works: a world already at 10 with 10 players does
        // not drop below 10 under load, while the same world without the option does.
        World settled = BukkitStubs.world("w", 10, 12, 10);
        int[] withOption    = target(settled, settings(true),  10, 12, 120.0, false);
        int[] withoutOption = target(settled, settings(false), 10, 12, 120.0, false);
        assertEquals(10, withOption[0], "floor must hold simulation distance at the player count");
        assertTrue(withoutOption[0] < 10, "without the option the same load must reduce it");
    }

    @Test
    @DisplayName("profile caps are the last word, even against never-reduce-below-players")
    void profileCapsWinOverEverythingElse() throws Exception {
        config.adjustmentMode = "mixed";
        config.maxIncreaseStep = 8;
        config.maxDecreaseStep = 8;

        for (int cap : new int[]{2, 6, 8}) {
            config.profileMaxSimCap = cap;
            config.profileMaxViewCap = cap;
            World world = BukkitStubs.world("w", MAX_SIM, MAX_VIEW, 30);
            int[] out = target(world, settings(true), MAX_SIM, MAX_VIEW, 10.0, false);
            assertTrue(out[0] <= cap, "sim cap " + cap + " exceeded: " + out[0]);
            assertTrue(out[1] <= cap, "view cap " + cap + " exceeded: " + out[1]);
        }
    }
}
