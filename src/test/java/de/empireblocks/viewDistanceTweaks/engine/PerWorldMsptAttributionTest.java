package de.empireblocks.viewDistanceTweaks.engine;

import de.empireblocks.viewDistanceTweaks.BukkitStubs;
import de.empireblocks.viewDistanceTweaks.config.VdtConfig;
import de.empireblocks.worldmspttracker.api.WorldMsptSample;
import de.empireblocks.worldmspttracker.api.WorldMsptTracker;
import org.bukkit.World;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Per-world attribution rescales the server-wide MSPT figure; it does not replace it.
 *
 * That distinction is the whole feature, and getting it wrong fails silently in the worst
 * possible direction: the library reports a world's share of the tick, which on a
 * three-world server is a number around 15ms. Handed straight to calcReactiveDist() it never
 * exceeds decrease-mspt-threshold, so the plugin would stop reducing distances entirely
 * while every log line and every command still looked healthy. Nothing would say so.
 *
 * So these tests pin the scale, not just the arithmetic.
 */
class PerWorldMsptAttributionTest {

    private static final double EPSILON = 1e-9;

    private VdtConfig config;
    private World overworld;
    private World nether;
    private World end;

    @BeforeEach
    void setUp() {
        config = new VdtConfig();
        config.perWorldMsptEnabled = true;
        config.perWorldMsptMinFactor = 0.5;
        config.perWorldMsptMaxFactor = 2.0;
        config.decreaseMsptThreshold = 47.0;

        overworld = BukkitStubs.world("world", 8, 10, 3);
        nether    = BukkitStubs.world("world_nether", 8, 10, 1);
        end       = BukkitStubs.world("world_the_end", 8, 10, 0);
    }

    // -------------------------------------------------------------------------
    // The scale
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a world carrying its fair share is judged by the unchanged server-wide figure")
    void fairShareIsNeutral() {
        PerWorldMsptTracker tracker = trackerWith(Map.of(overworld, 0.5, nether, 0.5));

        assertEquals(1.0, tracker.attributionFactor(overworld, 2), EPSILON);
        assertEquals(44.0, tracker.effectiveMspt(overworld, 44.0, 2), EPSILON);
    }

    @Test
    @DisplayName("a single world is never rescaled, so single-world servers behave exactly as before")
    void singleWorldIsUntouched() {
        PerWorldMsptTracker tracker = trackerWith(Map.of(overworld, 1.0));

        assertEquals(1.0, tracker.attributionFactor(overworld, 1), EPSILON);
        assertEquals(50.0, tracker.effectiveMspt(overworld, 50.0, 1), EPSILON);
    }

    @Test
    @DisplayName("an idle world is spared even when only one world has players")
    void idleWorldIsNotThrottledForABusyNeighbour() {
        // Regression, seen on a live server: with all players in the overworld, the empty end
        // was walked down step for step with it. attributionFactor bailed out at
        // activeWorlds == 1 and handed every world factor 1.0, so worlds contributing nothing
        // were judged by the full server-wide figure.
        PerWorldMsptTracker tracker = trackerWith(Map.of(overworld, 1.0, nether, 0.0));

        assertEquals(1.0, tracker.attributionFactor(overworld, 1), EPSILON,
                "the world carrying everything is still judged by the plain figure");
        assertEquals(config.perWorldMsptMinFactor, tracker.attributionFactor(nether, 1), EPSILON,
                "a world contributing nothing must not be judged by the whole server's figure");

        // With a decrease threshold of 8ms and the server at 9ms, that is the difference
        // between throttling the idle world and leaving it alone.
        assertTrue(tracker.effectiveMspt(overworld, 9.0, 1) > 8.0);
        assertFalse(tracker.effectiveMspt(nether, 9.0, 1) > 8.0);
    }

    @Test
    @DisplayName("an overloaded server still crosses the decrease threshold for the world at fault")
    void thresholdsKeepTheirMeaning() {
        // This is the regression that matters. The server is genuinely overloaded at 48ms,
        // and the nether is responsible for three quarters of it.
        PerWorldMsptTracker tracker = trackerWith(Map.of(overworld, 0.25, nether, 0.75));

        double netherJudgedAt = tracker.effectiveMspt(nether, 48.0, 2);
        double overworldJudgedAt = tracker.effectiveMspt(overworld, 48.0, 2);

        assertTrue(netherJudgedAt > config.decreaseMsptThreshold,
                "the world causing the load must still trip the decrease threshold, was " + netherJudgedAt);
        assertFalse(overworldJudgedAt > config.decreaseMsptThreshold,
                "the quiet world must not be throttled for its neighbour, was " + overworldJudgedAt);
    }

    // -------------------------------------------------------------------------
    // The arithmetic
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("carrying twice your share doubles the figure you are judged by")
    void factorTracksShareRelativeToEvenSplit() {
        PerWorldMsptTracker tracker = trackerWith(Map.of(overworld, 0.2, nether, 0.8));

        // fair share with two worlds is 0.5
        assertEquals(1.6, tracker.attributionFactor(nether, 2), EPSILON);      // 0.8 / 0.5
        assertEquals(0.5, tracker.attributionFactor(overworld, 2), EPSILON);   // 0.4 / 0.5, clamped at the floor
    }

    @Test
    @DisplayName("the factor is clamped at both ends")
    void clamping() {
        PerWorldMsptTracker tracker = trackerWith(Map.of(overworld, 0.001, nether, 0.999));

        // Without a ceiling this would be ~2.0 already; push the world count up to force it past.
        assertEquals(2.0, tracker.attributionFactor(nether, 4), EPSILON);
        // Without a floor a near-idle world would be told the server is practically empty.
        assertEquals(0.5, tracker.attributionFactor(overworld, 4), EPSILON);
    }

    @Test
    @DisplayName("a narrower clamp is honoured")
    void clampIsConfigurable() {
        config.perWorldMsptMinFactor = 0.9;
        config.perWorldMsptMaxFactor = 1.1;
        PerWorldMsptTracker tracker = trackerWith(Map.of(overworld, 0.2, nether, 0.8));

        assertEquals(1.1, tracker.attributionFactor(nether, 2), EPSILON);
        assertEquals(0.9, tracker.attributionFactor(overworld, 2), EPSILON);
    }

    @Test
    @DisplayName("a measured source is never rescaled, because its shares carry no information")
    void exactSourceIsLeftAlone() {
        // Regression, seen on a live Folia server. An exact source reports a region's tick
        // PERIOD, and every region keeping up reports the tick rate - so the shares come out
        // evenly split regardless of which world is busy. Redistributing by them scaled every
        // world, including the one holding all the players, by the same arbitrary 0.50.
        PerWorldMsptTracker tracker = new PerWorldMsptTracker(null, config,
                exactStub(Map.of(overworld, 0.33, nether, 0.33, end, 0.34)));

        assertEquals(1.0, tracker.attributionFactor(overworld, 1), EPSILON);
        assertEquals(1.0, tracker.attributionFactor(nether, 1), EPSILON);
        assertEquals(1.0, tracker.attributionFactor(end, 3), EPSILON);
        assertEquals(44.0, tracker.effectiveMspt(overworld, 44.0, 1), EPSILON);
    }

    // -------------------------------------------------------------------------
    // Degradation - every one of these has to yield plain server-wide behaviour
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("no library attached: the global figure passes through untouched")
    void noLibrary() {
        PerWorldMsptTracker tracker = new PerWorldMsptTracker(null, config);

        assertFalse(tracker.isActive());
        assertEquals(1.0, tracker.attributionFactor(overworld, 3), EPSILON);
        assertEquals(42.0, tracker.effectiveMspt(overworld, 42.0, 3), EPSILON);
        assertTrue(tracker.samples().isEmpty());
    }

    @Test
    @DisplayName("still warming up: the global figure passes through untouched")
    void noDataYet() {
        PerWorldMsptTracker tracker = new PerWorldMsptTracker(null, config,
                stub(Map.of(overworld, 0.9, nether, 0.1), false));

        assertFalse(tracker.isActive());
        assertEquals(1.0, tracker.attributionFactor(overworld, 2), EPSILON);
    }

    @Test
    @DisplayName("an unobserved world is not rescaled")
    void unknownWorld() {
        PerWorldMsptTracker tracker = trackerWith(Map.of(overworld, 1.0));
        World unseen = BukkitStubs.world("unseen", 8, 10, 1);

        assertEquals(1.0, tracker.attributionFactor(unseen, 2), EPSILON);
        assertEquals(37.0, tracker.effectiveMspt(unseen, 37.0, 2), EPSILON);
        assertEquals(37.0, tracker.rawMspt(unseen, 37.0), EPSILON);
    }

    @Test
    @DisplayName("a library that throws does not take a distance check down with it")
    void libraryFaultsAreContained() {
        WorldMsptTracker exploding = (WorldMsptTracker) Proxy.newProxyInstance(
                WorldMsptTracker.class.getClassLoader(),
                new Class<?>[]{WorldMsptTracker.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "hasData" -> true;
                    case "toString" -> "exploding";
                    case "hashCode" -> 0;
                    case "equals"   -> proxy == args[0];
                    default -> throw new IllegalStateException("library fault");
                });
        PerWorldMsptTracker tracker = new PerWorldMsptTracker(null, config, exploding);

        assertEquals(1.0, tracker.attributionFactor(overworld, 2), EPSILON);
        assertEquals(30.0, tracker.effectiveMspt(overworld, 30.0, 2), EPSILON);
        assertTrue(tracker.samples().isEmpty());
    }

    @Test
    @DisplayName("a nonsensical share is ignored rather than propagated")
    void garbageShare() {
        PerWorldMsptTracker tracker = trackerWith(Map.of(overworld, Double.NaN, nether, 0.5));

        assertEquals(1.0, tracker.attributionFactor(overworld, 2), EPSILON);
        assertEquals(45.0, tracker.effectiveMspt(overworld, 45.0, 2), EPSILON);
    }

    @Test
    @DisplayName("zero active worlds cannot divide by zero")
    void noActiveWorlds() {
        PerWorldMsptTracker tracker = trackerWith(Map.of(overworld, 0.5, nether, 0.5));

        assertEquals(1.0, tracker.attributionFactor(overworld, 0), EPSILON);
    }

    // -------------------------------------------------------------------------
    // Reporting
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("shares and worst-world are reported straight through")
    void reporting() {
        PerWorldMsptTracker tracker = trackerWith(Map.of(overworld, 0.3, nether, 0.7));

        assertEquals(0.7, tracker.shareOf(nether), EPSILON);
        assertEquals("world_nether", tracker.worstWorld().world().getName());
        assertEquals(2, tracker.samples().size());
        assertEquals("world_nether", tracker.samples().get(0).world().getName(), "worst first");
    }

    @Test
    @DisplayName("describe() says why there is nothing to show")
    void describeExplainsItself() {
        config.perWorldMsptEnabled = false;
        assertEquals("disabled", new PerWorldMsptTracker(null, config).describe());

        config.perWorldMsptEnabled = true;
        assertEquals("not started", new PerWorldMsptTracker(null, config).describe());

        assertTrue(new PerWorldMsptTracker(null, config, stub(Map.of(overworld, 1.0), false))
                .describe().contains("warming up"));
    }

    // -------------------------------------------------------------------------
    // Stubs
    // -------------------------------------------------------------------------

    private PerWorldMsptTracker trackerWith(Map<World, Double> shares) {
        return new PerWorldMsptTracker(null, config, stub(shares, true));
    }

    /** A WorldMsptTracker that reports fixed shares, marked as measured rather than estimated. */
    private static WorldMsptTracker exactStub(Map<World, Double> shares) {
        return stub(shares, true, true);
    }

    /** A WorldMsptTracker that reports fixed shares. mspt is derived so the two agree. */
    private static WorldMsptTracker stub(Map<World, Double> shares, boolean hasData) {
        return stub(shares, hasData, false);
    }

    private static WorldMsptTracker stub(Map<World, Double> shares, boolean hasData, boolean exact) {
        Map<World, WorldMsptSample> samples = new LinkedHashMap<>();
        shares.forEach((world, share) -> samples.put(world, new WorldMsptSample(
                world,
                Double.isNaN(share) ? Double.NaN : share * 50.0,
                0.0, 0.0, 0.0,
                share,
                false,
                exact)));

        List<WorldMsptSample> worstFirst = new ArrayList<>(samples.values());
        worstFirst.sort((a, b) -> Double.compare(b.shareOfTotal(), a.shareOfTotal()));

        return (WorldMsptTracker) Proxy.newProxyInstance(
                WorldMsptTracker.class.getClassLoader(),
                new Class<?>[]{WorldMsptTracker.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "hasData"           -> hasData;
                    case "sample"            -> samples.get((World) args[0]);
                    case "sampleAll"         -> List.copyOf(worstFirst);
                    case "isExactMeasurement" -> exact;
                    case "describeSource"    -> "stub";
                    case "isHost"            -> true;
                    case "isActive"          -> true;
                    case "hashCode"          -> 1;
                    case "equals"            -> proxy == args[0];
                    case "toString"          -> "stub-tracker";
                    default -> throw new UnsupportedOperationException(
                            "test stub has no answer for WorldMsptTracker." + method.getName());
                });
    }
}
