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
 * Counts chunks that are genuinely being GENERATED, per world, as a rate per second.
 *
 * The distinction matters: loading an existing chunk off disk is comparatively cheap,
 * while generating a new one runs the whole terrain pipeline and is what actually
 * freezes the main thread when someone crosses unexplored terrain at elytra speed.
 * mspt-variance already sees the resulting stutter, but only as an unexplained spike -
 * this sees the cause, so the engine can hold distances down *while* it happens rather
 * than reacting a cycle later.
 *
 * ChunkPopulateEvent is the reliable "this was just generated" signal; ChunkLoadEvent
 * with isNewChunk() covers server versions/paths where populate doesn't fire.
 */
public final class ChunkGenTracker implements Listener {

    private final VdtConfig config;

    // FIX (2.7.1): the VALUES were atomic but the maps themselves were plain HashMaps.
    // On Folia chunk events fire on region threads, so concurrent computeIfAbsent could
    // corrupt the map or spin, and tick() iterating entrySet() while an event inserted
    // could throw ConcurrentModificationException. Both maps are concurrent now.
    private final Map<String, AtomicInteger> currentWindow = new ConcurrentHashMap<>();
    private final Map<String, Integer>       lastRate      = new ConcurrentHashMap<>();

    // FIX: a freshly generated chunk fires ChunkPopulateEvent AND ChunkLoadEvent with
    // isNewChunk() == true, and both handlers below counted it. Every rate was therefore
    // roughly double the truth, so chunks-per-second-threshold: 15 actually tripped at
    // around 7 real chunks per second and /vdt status reported inflated numbers. Keeping
    // the second listener is still right - it covers paths where populate does not fire -
    // but the pair has to be de-duplicated. This holds the chunk keys already counted in
    // the current one-second window; it is cleared with the window, so it stays as small
    // as the generation rate itself.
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

        // Duplicate suppression has to come FIRST, so that one chunk produces exactly one
        // decision per window no matter how many events carry it.
        //
        // FIX: the pre-gen check used to sit above this line, and consumed the claim before
        // the chunk was ever marked as seen. A generated chunk arrives twice - once through
        // ChunkPopulateEvent, once through ChunkLoadEvent - so the first arrival took the
        // claim and returned, and the second found no claim and counted the chunk. Every
        // pre-generated chunk therefore fed the safeguard it was explicitly excluded from,
        // and a pre-generation run tripped the very clamp the exclusion exists to prevent:
        // distance increases locked and view distance pinned to the emergency value while
        // the plugin generated terrain by itself. Two separately correct fixes - the
        // duplicate suppression from 2.8.1 and the claim from 2.9.0 - cancelling out.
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

    /**
     * Drops the bookkeeping for a world that is no longer loaded.
     *
     * FIX: both maps are keyed by world name and nothing removed them, so a server that
     * creates and discards worlds at runtime - minigame arenas, per-player plots - kept an
     * entry per world for the lifetime of the process. DistanceEngine#forgetWorld() exists
     * for exactly this and already cleared its own six maps and the complexity weigher,
     * but not these two: the same leak, in the one per-world collection nobody came back to.
     */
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
