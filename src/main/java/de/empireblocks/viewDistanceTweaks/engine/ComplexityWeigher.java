package de.empireblocks.viewDistanceTweaks.engine;

import de.empireblocks.viewDistanceTweaks.config.VdtConfig;
import org.bukkit.Chunk;
import org.bukkit.World;
import org.bukkit.block.BlockState;
import org.bukkit.entity.Player;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Estimates how expensive a world's loaded chunks actually are, instead of assuming
 * every chunk costs the same.
 *
 * An ocean chunk costs almost nothing; a chunk holding a 500-hopper sorting system can
 * dominate a tick on its own. The plain (2d+1)^2 * players formula treats both as one
 * unit, so a world full of redstone gets the same budget as a world full of water.
 *
 * The catch is that inspecting chunks is itself work. Walking every loaded chunk every
 * cycle would cost more than the feature saves, so this SAMPLES a bounded number of
 * loaded chunks per world, derives an average multiplier from them, and caches it until
 * the next refresh. The multiplier is what the budget calculation uses — never a
 * per-chunk figure.
 */
public final class ComplexityWeigher {

    private final VdtConfig config;

    // worldName -> average cost multiplier (1.0 == an ordinary chunk)
    private final Map<String, Double> multipliers = new HashMap<>();

    // Round-robin offset per world so repeated samples don't always hit the same chunks.
    private final Map<String, Integer> sampleCursor = new HashMap<>();

    public ComplexityWeigher(VdtConfig config) {
        this.config = config;
    }

    /** Cost multiplier for this world; 1.0 when the feature is off or nothing was sampled. */
    public double multiplierFor(String worldName) {
        if (!config.complexityWeightingEnabled) return 1.0;
        return multipliers.getOrDefault(worldName, 1.0);
    }

    /**
     * Re-samples every world. Called on the global refresh interval, not per tick.
     * Uses getTileEntities(false) — the non-snapshot variant, which avoids copying
     * every block state just to count them.
     */
    public void refresh(Iterable<World> worlds) {
        if (!config.complexityWeightingEnabled) {
            multipliers.clear();
            return;
        }

        for (World world : worlds) {
            List<Player> players = world.getPlayers();
            if (players.isEmpty()) {
                multipliers.put(world.getName(), 1.0);
                continue;
            }

            // FIX (2.7.1): this used to call world.getLoadedChunks(), which allocates an
            // array of EVERY loaded chunk — 15k+ entries on a busy server — just to read 40
            // of them. Sampling a ring around each player avoids that allocation entirely
            // and is the better sample anyway: the chunks that cost tick time are the ones
            // near players, not whatever happens to sit at the front of a global array.
            int budget = config.complexitySampleChunks;
            int perPlayer = Math.max(1, budget / players.size());
            int cursor = sampleCursor.getOrDefault(world.getName(), 0);

            double total = 0.0;
            int counted = 0;

            for (Player player : players) {
                Chunk origin = player.getLocation().getChunk();
                for (int i = 0; i < perPlayer && counted < budget; i++) {
                    // Walk outwards in a small square spiral, offset by the cursor so
                    // repeated refreshes don't keep measuring the exact same chunks.
                    int step = cursor + i;
                    int ring = (int) Math.sqrt(step);
                    int dx = (step % (2 * ring + 1)) - ring;
                    int dz = ring - Math.abs(dx);

                    int cx = origin.getX() + dx;
                    int cz = origin.getZ() + dz;
                    if (!world.isChunkLoaded(cx, cz)) continue;

                    total += weightOf(world.getChunkAt(cx, cz));
                    counted++;
                }
            }

            sampleCursor.put(world.getName(), (cursor + perPlayer) % 64);
            multipliers.put(world.getName(), counted == 0 ? 1.0 : total / counted);
        }
    }

    /** Base cost of one chunk plus the configured surcharge for each tile entity in it. */
    private double weightOf(Chunk chunk) {
        double weight = config.complexityDefaultWeight;
        try {
            // false = no snapshot; we only read the block type, never mutate anything.
            BlockState[] tiles = chunk.getTileEntities(false);
            for (BlockState state : tiles) {
                String type = state.getType().name().toUpperCase(Locale.ROOT);
                Double extra = config.complexityWeights.get(type);
                if (extra != null) weight += extra;
            }
        } catch (Throwable t) {
            // A chunk can be unloaded between the isChunkLoaded check and here; that is normal
            // and simply means this sample contributes its base weight.
        }
        return weight;
    }

    /** For /vdt status: the sampled multiplier rendered for display. */
    public String describe(String worldName) {
        if (!config.complexityWeightingEnabled) return "off";
        return String.format(Locale.ROOT, "%.2fx", multiplierFor(worldName));
    }
}
