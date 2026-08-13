package de.empireblocks.viewDistanceTweaks.engine;

import de.empireblocks.viewDistanceTweaks.config.VdtConfig;
import org.bukkit.Chunk;
import org.bukkit.World;
import org.bukkit.entity.Player;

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
 * Rather than guessing at a dispersion metric, this counts the ACTUAL number of distinct
 * chunks the players occupy. overlapRatio = 1 - (distinctChunks / players) is then a
 * direct measure of how much they share, and the bonus scales with it.
 */
public final class ClusterAnalyzer {

    private final VdtConfig config;

    public ClusterAnalyzer(VdtConfig config) {
        this.config = config;
    }

    /**
     * Extra distance this world may afford because its players are clustered.
     *
     * @return 0..max-bonus, always 0 when the feature is off or too few players are present
     */
    public int bonusFor(World world) {
        if (!config.densityScalingEnabled) return 0;

        List<Player> players = world.getPlayers();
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
    private int largestClusterSize(List<Player> players) {
        int n = players.size();
        int[] chunkX = new int[n];
        int[] chunkZ = new int[n];
        for (int i = 0; i < n; i++) {
            Chunk c = players.get(i).getLocation().getChunk();
            chunkX[i] = c.getX();
            chunkZ[i] = c.getZ();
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

    /**
     * Distinct chunks occupied by this world's players, for /vdt status. A value well
     * below the player count means heavy overlap.
     */
    public int distinctOccupiedChunks(World world) {
        Set<Long> chunks = new HashSet<>();
        for (Player p : world.getPlayers()) {
            Chunk c = p.getLocation().getChunk();
            chunks.add(((long) c.getX() << 32) ^ (c.getZ() & 0xffffffffL));
        }
        return chunks.size();
    }
}
