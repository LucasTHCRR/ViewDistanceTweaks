package de.empireblocks.viewDistanceTweaks;

import de.empireblocks.viewDistanceTweaks.config.VdtConfig;
import de.empireblocks.viewDistanceTweaks.engine.ClusterAnalyzer;
import de.empireblocks.viewDistanceTweaks.engine.PlayerSnapshot;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Density scaling: how much extra distance a world earns because its players stand together.
 *
 * Pure arithmetic over player positions, and it had almost no coverage. The point of the
 * feature is that the proactive formula assumes every player loads their own private ring of
 * chunks, which is badly wrong when twenty people share one farm.
 */
class ClusterAnalyzerTest {

    private VdtConfig config;
    private ClusterAnalyzer analyzer;

    @BeforeEach
    void setUp() {
        config = new VdtConfig();
        config.densityScalingEnabled = true;
        config.densityClusterPlayerThreshold = 3;
        config.densityClusterRadius = 8;
        config.densityMaxBonus = 4;
        analyzer = new ClusterAnalyzer(config);
    }

    /** Players at given chunk coordinates. */
    private static List<PlayerSnapshot.Snap> at(int... coords) {
        List<PlayerSnapshot.Snap> out = new ArrayList<>();
        for (int i = 0; i < coords.length; i += 2) {
            out.add(new PlayerSnapshot.Snap(UUID.randomUUID(), "world", coords[i], coords[i + 1], false, false, 0));
        }
        return out;
    }

    @Test
    @DisplayName("the feature off means no bonus, whatever the players do")
    void disabledGivesNothing() {
        config.densityScalingEnabled = false;
        assertEquals(0, analyzer.bonusFor(at(0, 0, 1, 1, 2, 2, 3, 3)));
    }

    @Test
    @DisplayName("too few players to call it a cluster")
    void belowThreshold() {
        assertEquals(0, analyzer.bonusFor(at(0, 0, 1, 1)));
        assertEquals(0, analyzer.bonusFor(List.of()));
    }

    @Test
    @DisplayName("everybody in one place earns the full bonus")
    void oneTightCluster() {
        // Four players within a couple of chunks: one cluster holding the whole population.
        assertEquals(4, analyzer.bonusFor(at(10, 10, 11, 10, 10, 11, 11, 11)));
    }

    @Test
    @DisplayName("players scattered far apart earn nothing")
    void scattered() {
        // Each 100 chunks from the next, well past the 8-chunk radius.
        assertEquals(0, analyzer.bonusFor(at(0, 0, 100, 0, 200, 0, 300, 0)));
    }

    @Test
    @DisplayName("the bonus scales with how much of the population is clustered")
    void partialCluster() {
        // Four together, four spread out: half the population in one group -> half the bonus.
        List<PlayerSnapshot.Snap> players = at(
                0, 0, 1, 0, 0, 1, 1, 1,
                500, 0, 600, 0, 700, 0, 800, 0);
        assertEquals(2, analyzer.bonusFor(players));
    }

    @Test
    @DisplayName("the bonus never exceeds the configured maximum")
    void cappedAtMax() {
        List<PlayerSnapshot.Snap> many = new ArrayList<>();
        for (int i = 0; i < 40; i++) many.add(
                new PlayerSnapshot.Snap(UUID.randomUUID(), "world", i % 3, i % 3, false, false, 0));
        assertTrue(analyzer.bonusFor(many) <= config.densityMaxBonus);
    }

    @Test
    @DisplayName("clustering is transitive: a chain counts as one group")
    void chainedCluster() {
        // Each within radius of the next but the ends far apart - single-link clustering
        // should still see one group, which is what "sharing chunks" actually looks like
        // along a road or a rail line.
        assertEquals(4, analyzer.bonusFor(at(0, 0, 7, 0, 14, 0, 21, 0)));
    }

    @Test
    @DisplayName("the radius is respected exactly")
    void radiusBoundary() {
        config.densityClusterRadius = 5;
        // 5 chunks apart: inside. 6 apart: outside, so no group reaches the threshold.
        assertTrue(analyzer.bonusFor(at(0, 0, 5, 0, 10, 0)) > 0);
        assertEquals(0, analyzer.bonusFor(at(0, 0, 6, 0, 12, 0)));
    }
}
