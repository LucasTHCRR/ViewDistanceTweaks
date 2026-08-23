package de.empireblocks.viewDistanceTweaks.engine;

import de.empireblocks.viewDistanceTweaks.config.VdtConfig;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Measures how spread out a world's players are, and turns that into a distance bonus.
 *
 * The proactive formula assumes every player loads their own private (2d+1)^2 chunks.
 * That holds when players are scattered, but 20 people standing around one community
 * farm share almost the same chunks — the formula then massively over-estimates the real
 * load and needlessly starves the world of view distance.
 *
 * Rather than guessing at a dispersion metric, this finds the largest group of players
 * that are actually within cluster-radius of each other and scales the bonus by what
 * share of the world's population that group holds.
 */
public final class ClusterAnalyzer {

    private final VdtConfig config;

    public ClusterAnalyzer(VdtConfig config) {
        this.config = config;
    }

    /**
     * Extra distance this world may afford because its players are clustered.
     *
     * FIX (Folia): this used to take a World and call getLocation() on each of its players
     * from the check cycle's thread. A player's position belongs to their own region, and
     * the players of one world can sit in as many regions as there are players, so there
     * was no thread from which that loop could be correct. It now works from
     * {@link PlayerSnapshot}, which each region fills in for its own players.
     *
     * @return 0..max-bonus, always 0 when the feature is off or too few players are present
     */
    public int bonusFor(List<PlayerSnapshot.Snap> players) {
        if (!config.densityScalingEnabled) return 0;
        if (players.size() < config.densityClusterPlayerThreshold) return 0;

        int largestCluster = largestClusterSize(players);
        if (largestCluster < config.densityClusterPlayerThreshold) return 0;

        // How much of the world's population sits in that one cluster: 0.0 .. 1.0
        double share = (double) largestCluster / players.size();

        // Scale the bonus with the share, so a world where only half the players are
        // clustered gets half the bonus of one where everybody is in the same place.
        int bonus = (int) Math.round(config.densityMaxBonus * share);
        return Math.max(0, Math.min(bonus, config.densityMaxBonus));
    }

    /**
     * Size of the biggest group of players within cluster-radius chunks of each other.
     *
     * Single-link clustering over player chunk coordinates. O(n^2) in the number of
     * players in one world, which is fine at Minecraft player counts and only runs on
     * the check interval, not per tick.
     */
    private int largestClusterSize(List<PlayerSnapshot.Snap> players) {
        int n = players.size();
        int[] chunkX = new int[n];
        int[] chunkZ = new int[n];
        for (int i = 0; i < n; i++) {
            chunkX[i] = players.get(i).chunkX();
            chunkZ[i] = players.get(i).chunkZ();
        }

        int radius   = config.densityClusterRadius;
        int radiusSq = radius * radius;
        boolean[] visited = new boolean[n];
        int largest = 0;

        for (int i = 0; i < n; i++) {
            if (visited[i]) continue;
            // Flood-fill this connected group
            Set<Integer> group = new HashSet<>();
            int[] stack = new int[n];
            int top = 0;
            stack[top++] = i;
            visited[i] = true;
            while (top > 0) {
                int cur = stack[--top];
                group.add(cur);
                for (int j = 0; j < n; j++) {
                    if (visited[j]) continue;
                    int dx = chunkX[cur] - chunkX[j];
                    int dz = chunkZ[cur] - chunkZ[j];
                    if (dx * dx + dz * dz <= radiusSq) {
                        visited[j] = true;
                        stack[top++] = j;
                    }
                }
            }
            largest = Math.max(largest, group.size());
        }
        return largest;
    }
}
