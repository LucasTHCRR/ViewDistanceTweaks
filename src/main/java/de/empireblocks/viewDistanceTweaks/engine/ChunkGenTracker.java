package de.empireblocks.viewDistanceTweaks.engine;

import de.empireblocks.viewDistanceTweaks.config.VdtConfig;
import org.bukkit.Chunk;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.event.world.ChunkPopulateEvent;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Counts chunks being generated, per world, as a rate per second.
 *
 * Loading an existing chunk is cheap; generating one runs the whole terrain pipeline.
 * ChunkPopulateEvent is the reliable signal, ChunkLoadEvent with isNewChunk() covers
 * paths where populate does not fire.
 */
public final class ChunkGenTracker implements Listener {

    private final VdtConfig config;

    // The VALUES were atomic but the maps themselves were plain HashMaps.
    // On Folia chunk events fire on region threads, so concurrent computeIfAbsent could
    // corrupt the map or spin, and tick() iterating entrySet() while an event inserted
    // could throw ConcurrentModificationException. Both maps are concurrent now.
    private final Map<String, AtomicInteger> currentWindow = new ConcurrentHashMap<>();
    private final Map<String, Integer>       lastRate      = new ConcurrentHashMap<>();

    // A new chunk fires both events, so the two listeners would double every rate.
    // Keys counted in the current window; cleared with it.
    private final Set<Long> countedThisWindow = ConcurrentHashMap.newKeySet();

    // Chunks the pre-generator asked for. Without this the plugin fights itself: pre-gen
    // creates terrain, this tracker sees the generation, and the engine then locks
    // distance increases and clamps view distance to chunkGenEmergencyViewDistance -
    // so starting a manual /vdt pregen with players online would drop everyone's view
    // distance. Only the chunks pre-gen requested are excluded; genuine player-driven
    // generation in the same world still counts.
    private final Set<Long> preGenClaimed = ConcurrentHashMap.newKeySet();

    private int ticksInWindow = 0;

    public ChunkGenTracker(VdtConfig config) {
        this.config = config;
    }

    // MONITOR: purely observational, and it must not matter whether another plugin
    // cancels anything - we only want to know that generation happened.
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = false)
    public void onChunkPopulate(ChunkPopulateEvent event) {
        if (!config.chunkGenSafeguardEnabled) return;
        count(event.getChunk());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = false)
    public void onChunkLoad(ChunkLoadEvent event) {
        if (!config.chunkGenSafeguardEnabled) return;
        if (!event.isNewChunk()) return; // an existing chunk read from disk is not generation
        count(event.getChunk());
    }

    /** Counts a chunk once per window, whichever of the two events reaches us first. */
    private void count(Chunk chunk) {
        long k = key(chunk);

        // Order matters: dedup before the pre-gen claim. The other way round the first
        // event consumed the claim and the second counted the chunk anyway.
        if (!countedThisWindow.add(k)) return;

        // Pre-gen's own terrain is not a symptom of player load, so it must not trip the
        // safeguard that exists to react to players outrunning the generator.
        if (preGenClaimed.remove(k)) return;

        currentWindow.computeIfAbsent(chunk.getWorld().getName(), w -> new AtomicInteger()).incrementAndGet();
    }

    /**
     * Identifies a chunk within the current window. The world name is folded in via its
     * hash because two worlds can hold the same coordinates, and a collision would only
     * ever drop a single count from a one-second sample.
     */
    private static long key(Chunk chunk) {
        return key(chunk.getWorld().getName(), chunk.getX(), chunk.getZ());
    }

    private static long key(String worldName, int chunkX, int chunkZ) {
        long coords = ((long) chunkX << 32) ^ (chunkZ & 0xffffffffL);
        return coords * 31 + worldName.hashCode();
    }

    /**
     * Called once per tick by the engine. Every 20 ticks the running counts become the
     * published per-second rate and the window resets.
     */
    public void tick() {
        if (++ticksInWindow < 20) return;
        ticksInWindow = 0;
        lastRate.clear();
        for (Map.Entry<String, AtomicInteger> e : currentWindow.entrySet()) {
            lastRate.put(e.getKey(), e.getValue().getAndSet(0));
        }
        countedThisWindow.clear();
    }

    /** Newly generated chunks per second in this world, from the last completed second. */
    public int getRate(String worldName) {
        return lastRate.getOrDefault(worldName, 0);
    }

    /** True while this world is generating terrain faster than the configured threshold. */
    public boolean isGenerating(String worldName) {
        return config.chunkGenSafeguardEnabled
                && getRate(worldName) >= config.chunkGenPerSecondThreshold;
    }

    /** Wie {@link #isGenerating(String)}, greift aber erst, wenn der Server auch belastet ist. */
    public boolean isGenerating(String worldName, double mspt) {
        return isGenerating(worldName) && mspt >= config.chunkGenMinMspt;
    }

    /**
     * Marks a chunk as pre-generator work, so the next generation event for it is not
     * counted as player-driven load. Claims are consumed on first use; {@link #clearPreGenClaims()}
     * drops any that never generated (cancelled run, chunk already existed on disk).
     */
    public void claimForPreGen(String worldName, int chunkX, int chunkZ) {
        preGenClaimed.add(key(worldName, chunkX, chunkZ));
    }

    /** Drops all outstanding pre-gen claims - called when a run stops, pauses or is cancelled. */
    public void clearPreGenClaims() {
        preGenClaimed.clear();
    }

    /** Drops a world's bookkeeping. Both maps are keyed by name and leak otherwise. */
    public void forget(String worldName) {
        currentWindow.remove(worldName);
        lastRate.remove(worldName);
    }

    public void reset() {
        currentWindow.clear();
        lastRate.clear();
        countedThisWindow.clear();
        preGenClaimed.clear();
        ticksInWindow = 0;
    }
}
