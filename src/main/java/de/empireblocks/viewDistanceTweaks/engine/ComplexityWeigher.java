package de.empireblocks.viewDistanceTweaks.engine;

import de.empireblocks.viewDistanceTweaks.config.VdtConfig;
import de.empireblocks.viewDistanceTweaks.util.SchedulerAdapter;
import org.bukkit.Chunk;
import org.bukkit.World;
import org.bukkit.block.BlockState;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.DoubleAdder;
import java.util.concurrent.atomic.AtomicInteger;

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
 * the next refresh. The multiplier is what the budget calculation uses - never a
 * per-chunk figure.
 */
public final class ComplexityWeigher {

    private final VdtConfig config;
    private final SchedulerAdapter scheduler;

    // worldName -> average cost multiplier (1.0 == an ordinary chunk).
    // Concurrent: on Folia each sample lands on the region owning that chunk, so the
    // published result is written from whichever region finished last.
    private final Map<String, Double> multipliers = new ConcurrentHashMap<>();

    // Round-robin offset per world so repeated samples don't always hit the same chunks.
    private final Map<String, Integer> sampleCursor = new ConcurrentHashMap<>();

    public ComplexityWeigher(VdtConfig config, SchedulerAdapter scheduler) {
        this.config = config;
        this.scheduler = scheduler;
    }

    /** Cost multiplier for this world; 1.0 when the feature is off or nothing was sampled. */
    public double multiplierFor(String worldName) {
        if (!config.complexityWeightingEnabled) return 1.0;
        return multipliers.getOrDefault(worldName, 1.0);
    }

    /**
     * Re-samples every world. Called on the global refresh interval, not per tick.
     * Uses getTileEntities(false) - the non-snapshot variant, which avoids copying
     * every block state just to count them.
     */
    public void refresh(Iterable<World> worlds, PlayerSnapshot snapshot) {
        if (!config.complexityWeightingEnabled) {
            multipliers.clear();
            return;
        }

        for (World world : worlds) {
            List<PlayerSnapshot.Snap> players = snapshot.inWorld(world.getName());
            if (players.isEmpty()) {
                multipliers.put(world.getName(), 1.0);
                continue;
            }

            // FIX (2.7.1): this used to call world.getLoadedChunks(), which allocates an
            // array of EVERY loaded chunk - 15k+ entries on a busy server - just to read 40
            // of them. Sampling a ring around each player avoids that allocation entirely
            // and is the better sample anyway: the chunks that cost tick time are the ones
            // near players, not whatever happens to sit at the front of a global array.
            int budget = config.complexitySampleChunks;
            int perPlayer = Math.max(1, budget / players.size());
            int cursor = sampleCursor.getOrDefault(world.getName(), 0);

            // FIX (Folia): the sample used to run start to finish on the check cycle's
            // thread - player positions, isChunkLoaded, getChunkAt and getTileEntities, all
            // of it region-owned data reached across regions. Each chunk is now measured on
            // the region that owns it, and the world's multiplier is published once the
            // samples for that pass have come back. The figure is therefore one refresh
            // interval old on Folia; on Paper every dispatch is inline and it is not.
            final String name = world.getName();
            final DoubleAdder total = new DoubleAdder();
            final AtomicInteger counted = new AtomicInteger();

            // FIX: the pass used to publish from whichever sample finished last, detected as
            // "outstanding hit zero", and then wrote 1.0 after the loop if outstanding was
            // already zero by then. On Paper runForChunk executes INLINE, so every sample
            // finished inside the loop and outstanding was always zero afterwards - that
            // line therefore overwrote the measured multiplier with 1.0 on every cycle, and
            // use-complexity-weighting silently did nothing at all on Paper.
            //
            // The dispatch loop now counts as an outstanding participant of its own and
            // releases itself at the end. Whoever drops the counter to zero publishes: the
            // loop itself when every sample already ran inline, the last callback when they
            // are still in flight. There is no longer a state where nobody publishes, and
            // none where a finished result is overwritten.
            final AtomicInteger outstanding = new AtomicInteger(1);

            // FIX: the cap read `outstanding`, which is back at zero after every inline
            // sample, so on Paper it never tripped and a world with more players than the
            // budget sampled one chunk per player instead. Count what was dispatched.
            int dispatched = 0;

            for (PlayerSnapshot.Snap player : players) {
                for (int i = 0; i < perPlayer && dispatched < budget; i++) {
                    int[] offset = spiralOffset(cursor + i);
                    final int cx = player.chunkX() + offset[0];
                    final int cz = player.chunkZ() + offset[1];
                    dispatched++;
                    outstanding.incrementAndGet();
                    // FIX: a refused dispatch used to leave its participant standing
                    // forever. The counter is what decides who publishes, so on a Folia
                    // fork whose region scheduler does not answer the way this expects,
                    // outstanding never reached zero, nobody published, and every world
                    // kept whatever multiplier it had - 1.00x from the start, in practice.
                    // The same shape of silent nothing as the publish bug above, one layer
                    // down. A dispatch that did not take releases its own participant.
                    boolean accepted = scheduler.runForChunk(world, cx, cz, () -> {
                        try {
                            // Only chunks already resident are measured: loading one just to
                            // weigh it would cost more than the whole feature saves.
                            if (world.isChunkLoaded(cx, cz)) {
                                total.add(weightOf(world.getChunkAt(cx, cz)));
                                counted.incrementAndGet();
                            }
                        } catch (Throwable ignored) {
                            // Chunk went away between the check and the read; it simply
                            // contributes nothing to this pass.
                        } finally {
                            publishIfDone(name, total, counted, outstanding);
                        }
                    });
                    if (!accepted) publishIfDone(name, total, counted, outstanding);
                }
            }
            publishIfDone(name, total, counted, outstanding);   // the loop releases itself

            sampleCursor.put(name, (cursor + perPlayer) % 64);
        }
    }

    /** Publishes this world's multiplier once the dispatch loop and every sample are done. */
    private void publishIfDone(String world, DoubleAdder total, AtomicInteger counted,
                               AtomicInteger outstanding) {
        if (outstanding.decrementAndGet() != 0) return;
        int n = counted.get();
        multipliers.put(world, n == 0 ? 1.0 : total.sum() / n);
    }

    /**
     * Chunk offset number {@code i} of a square spiral around the origin.
     *
     * FIX: the previous formula derived dz as {@code ring - abs(dx)}, which is never
     * negative - so every sample landed in the same half-plane and the whole world's cost
     * multiplier was measured from one side of each player. A hopper array a single chunk
     * in the opposite direction was invisible, and with use-complexity-weighting on that
     * multiplier moves real chunk budget between worlds.
     *
     * Ring r holds the 8r chunks with {@code max(|x|,|z|) == r}, walked edge by edge, so
     * successive indices cover a complete square around the player: index 0..80 is exactly
     * the 9x9 block centred on them, with all four quadrants equally represented.
     */
    static int[] spiralOffset(int i) {
        if (i <= 0) return new int[]{0, 0};
        int ring    = (int) Math.ceil((Math.sqrt(i + 1.0) - 1.0) / 2.0);
        int prev    = (2 * ring - 1) * (2 * ring - 1); // chunks in all smaller rings
        int idx     = i - prev;                        // 0 .. 8*ring-1 within this ring
        int sideLen = 2 * ring;
        return switch (idx / sideLen) {
            case 0  -> new int[]{ ring,            -ring + 1 + idx % sideLen };
            case 1  -> new int[]{ ring - 1 - idx % sideLen,  ring };
            case 2  -> new int[]{-ring,             ring - 1 - idx % sideLen };
            default -> new int[]{-ring + 1 + idx % sideLen, -ring };
        };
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

    /**
     * Drops the bookkeeping for a world that is no longer loaded.
     *
     * FIX: both maps are keyed by world name and nothing removed them, so a server that
     * creates and discards worlds at runtime - minigame arenas, per-player plots - kept an
     * entry per world for the lifetime of the process. DistanceEngine#forgetWorld() exists
     * for exactly this and cleared its own six maps, but not these two.
     */
    public void forget(String worldName) {
        multipliers.remove(worldName);
        sampleCursor.remove(worldName);
    }

    /** For /vdt status: the sampled multiplier rendered for display. */
    public String describe(String worldName) {
        if (!config.complexityWeightingEnabled) return "off";
        return String.format(Locale.ROOT, "%.2fx", multiplierFor(worldName));
    }
}
