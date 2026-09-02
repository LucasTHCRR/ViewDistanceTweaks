package de.empireblocks.viewDistanceTweaks;

import de.empireblocks.viewDistanceTweaks.config.VdtConfig;
import de.empireblocks.viewDistanceTweaks.engine.ConfigAnalyzer;
import de.empireblocks.viewDistanceTweaks.engine.DistanceEngine;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What /vdt analyze concludes from a server's own history.
 *
 * Every finding is advice an admin will act on, so a wrong one is worse than none: it sends
 * somebody to change a setting that was not the problem. These pin the reasoning rather than
 * the wording.
 */
class ConfigAnalyzerTest {

    private VdtConfig config;
    private ConfigAnalyzer analyzer;

    @BeforeEach
    void setUp() {
        config = new VdtConfig();
        config.adjustmentMode = "mixed";
        config.increaseMsptThreshold = 40.0;
        config.decreaseMsptThreshold = 47.0;
        config.ticksPerCheck = 600;
        config.passedChecksForIncrease = 3;
        config.maxIncreaseStep = 2;
        config.maxDecreaseStep = 4;
        config.globalTickingChunkTarget = 5780;
        config.globalNonTickingChunkTarget = 6720;
        analyzer = new ConfigAnalyzer(config);
    }

    /** samples of (chunk count, mspt) */
    private static List<double[]> samples(int count, double chunks, double mspt) {
        List<double[]> out = new ArrayList<>();
        for (int i = 0; i < count; i++) out.add(new double[]{chunks, mspt});
        return out;
    }

    private static DistanceEngine.HistoryEntry change(int oldView, int newView) {
        return new DistanceEngine.HistoryEntry(
                System.currentTimeMillis(), "world", 8, 8, oldView, newView, "test");
    }

    private boolean mentions(List<ConfigAnalyzer.Finding> findings, String optionFragment) {
        return findings.stream().anyMatch(f -> f.option().contains(optionFragment));
    }

    @Test
    @DisplayName("too little data is said out loud, not papered over with a guess")
    void notEnoughData() {
        List<ConfigAnalyzer.Finding> f = analyzer.analyse(samples(3, 1000, 10), List.of(), 100);
        assertEquals(1, f.size());
        assertEquals(ConfigAnalyzer.Severity.FINE, f.get(0).severity());
        assertTrue(f.get(0).because().contains("3 MSPT samples"), f.get(0).because());
    }

    @Test
    @DisplayName("a server that never gets busy is told its ceiling is the limit")
    void idleServerHasHeadroom() {
        // Peak 8ms against a 40ms increase threshold: nowhere near working hard.
        List<ConfigAnalyzer.Finding> f = analyzer.analyse(samples(20, 1000, 8.0), List.of(), 10000);
        assertTrue(mentions(f, "max-view-distance"), "should point at the distance ceiling: " + f);
    }

    @Test
    @DisplayName("thresholds too close together are called a problem")
    void narrowThresholdGap() {
        config.increaseMsptThreshold = 45.0;   // 2ms of dead zone
        List<ConfigAnalyzer.Finding> f = analyzer.analyse(samples(20, 3000, 30.0), List.of(), 10000);

        assertTrue(mentions(f, "increase-mspt-threshold"));
        assertTrue(f.stream().anyMatch(x -> x.severity() == ConfigAnalyzer.Severity.PROBLEM));
    }

    @Test
    @DisplayName("the suggested threshold is never negative, however low the current one is")
    void suggestionStaysPositive() {
        // Seen live: subtracting a fixed 7 from a decrease threshold of 6 suggested "-1".
        config.decreaseMsptThreshold = 6.0;
        config.increaseMsptThreshold = 5.0;
        List<ConfigAnalyzer.Finding> f = analyzer.analyse(samples(20, 3000, 5.0), List.of(), 10000);

        ConfigAnalyzer.Finding gap = f.stream()
                .filter(x -> x.option().contains("increase-mspt-threshold"))
                .findFirst().orElseThrow();
        assertFalse(gap.suggestion().contains("-1"), "suggested a negative threshold: " + gap.suggestion());
        assertTrue(gap.suggestion().contains("try 5"), "expected a sane figure, got " + gap.suggestion());
    }

    @Test
    @DisplayName("the default pair is what gets suggested for the default decrease threshold")
    void suggestionMatchesShippedPair() {
        config.increaseMsptThreshold = 46.0;   // too close to 47
        List<ConfigAnalyzer.Finding> f = analyzer.analyse(samples(20, 3000, 20.0), List.of(), 10000);
        ConfigAnalyzer.Finding gap = f.stream()
                .filter(x -> x.option().contains("increase-mspt-threshold"))
                .findFirst().orElseThrow();
        assertTrue(gap.suggestion().contains("try 40"), "should land on the shipped 40/47: " + gap.suggestion());
    }

    @Test
    @DisplayName("a server over its threshold on average is told the plugin cannot fix that")
    void chronicallyOverloaded() {
        List<ConfigAnalyzer.Finding> f = analyzer.analyse(samples(20, 8000, 55.0), List.of(), 10000);
        assertTrue(f.stream().anyMatch(x -> x.because().contains("above the")),
                "should say the average itself is over the line: " + f);
    }

    @Test
    @DisplayName("a distance that keeps reversing direction is reported as hunting")
    void oscillationIsDetected() {
        List<DistanceEngine.HistoryEntry> history = List.of(
                change(8, 10), change(10, 8), change(8, 10), change(10, 8), change(8, 10), change(10, 8));
        List<ConfigAnalyzer.Finding> f = analyzer.analyse(samples(20, 3000, 30.0), history, 10000);
        assertTrue(mentions(f, "revert-increase-if-overloaded"), "should spot the oscillation: " + f);
    }

    @Test
    @DisplayName("a steady climb is not mistaken for oscillation")
    void steadyClimbIsFine() {
        List<DistanceEngine.HistoryEntry> history = List.of(
                change(8, 10), change(10, 12), change(12, 14), change(14, 16), change(16, 18), change(18, 20));
        List<ConfigAnalyzer.Finding> f = analyzer.analyse(samples(20, 3000, 30.0), history, 10000);
        assertFalse(mentions(f, "revert-increase-if-overloaded"), "a climb is not hunting: " + f);
    }

    @Test
    @DisplayName("the old slow defaults are flagged as slow")
    void slowClimbIsFlagged() {
        config.passedChecksForIncrease = 10;
        config.maxIncreaseStep = 1;
        // 10 checks * 30s / 1 chunk = five minutes per chunk
        List<ConfigAnalyzer.Finding> f = analyzer.analyse(samples(20, 3000, 20.0), List.of(), 10000);
        assertTrue(mentions(f, "passed-checks-for-increase"), "should flag the climb rate: " + f);
    }

    @Test
    @DisplayName("the shipped defaults are not flagged as slow")
    void currentDefaultsAreAcceptable() {
        List<ConfigAnalyzer.Finding> f = analyzer.analyse(samples(20, 3000, 20.0), List.of(), 10000);
        assertFalse(mentions(f, "passed-checks-for-increase"),
                "90s per two chunks should not be reported as slow: " + f);
    }

    @Test
    @DisplayName("shrinking slower than growing is a problem")
    void asymmetryTheWrongWayRound() {
        config.maxIncreaseStep = 4;
        config.maxDecreaseStep = 1;
        List<ConfigAnalyzer.Finding> f = analyzer.analyse(samples(20, 3000, 20.0), List.of(), 10000);
        assertTrue(mentions(f, "max-decrease-step"), "should object to giving back slower than taking: " + f);
    }

    @Test
    @DisplayName("a chunk budget that is the real ceiling is identified as such")
    void budgetIsTheCeiling() {
        // Budget nearly exhausted while MSPT stayed low: the budget limits, not performance.
        int budget = config.globalTickingChunkTarget + config.globalNonTickingChunkTarget;
        List<ConfigAnalyzer.Finding> f = analyzer.analyse(samples(20, budget * 0.98, 12.0), List.of(), 10000);
        assertTrue(mentions(f, "global-ticking-chunk-count-target"), "should point at the budget: " + f);
        assertTrue(f.stream().anyMatch(x -> x.suggestion().contains("Raise")));
    }

    @Test
    @DisplayName("a budget set beyond what the hardware carries is identified too")
    void budgetTooHigh() {
        int budget = config.globalTickingChunkTarget + config.globalNonTickingChunkTarget;
        List<ConfigAnalyzer.Finding> f = analyzer.analyse(samples(20, budget * 0.3, 55.0), List.of(), 10000);
        assertTrue(f.stream().anyMatch(x -> x.suggestion().contains("Lower")), "should suggest lowering: " + f);
    }

    @Test
    @DisplayName("the budget is not judged in modes that do not use it")
    void budgetIgnoredInReactiveMode() {
        config.adjustmentMode = "reactive";
        int budget = config.globalTickingChunkTarget + config.globalNonTickingChunkTarget;
        List<ConfigAnalyzer.Finding> f = analyzer.analyse(samples(20, budget * 0.98, 12.0), List.of(), 10000);
        assertFalse(mentions(f, "global-ticking-chunk-count-target"),
                "reactive mode does not consult the budget: " + f);
    }

    @Test
    @DisplayName("a healthy, well-configured server is told there is nothing to do")
    void nothingToReport() {
        List<ConfigAnalyzer.Finding> f = analyzer.analyse(samples(20, 4000, 25.0), List.of(), 10000);
        assertEquals(1, f.size(), "expected a single all-clear, got " + f);
        assertEquals(ConfigAnalyzer.Severity.FINE, f.get(0).severity());
    }
}
