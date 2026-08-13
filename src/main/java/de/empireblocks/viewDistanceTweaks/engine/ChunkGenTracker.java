package de.empireblocks.viewDistanceTweaks.engine;

import de.empireblocks.viewDistanceTweaks.config.VdtConfig;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.event.world.ChunkPopulateEvent;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Counts chunks that are genuinely being GENERATED, per world, as a rate per second.
 *
 * The distinction matters: loading an existing chunk off disk is comparatively cheap,
 * while generating a new one runs the whole terrain pipeline and is what actually
 * freezes the main thread when someone crosses unexplored terrain at elytra speed.
 * mspt-variance already sees the resulting stutter, but only as an unexplained spike —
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

    private int ticksInWindow = 0;

    public ChunkGenTracker(VdtConfig config) {
        this.config = config;
    }

    // MONITOR: purely observational, and it must not matter whether another plugin
    // cancels anything — we only want to know that generation happened.
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = false)
    public void onChunkPopulate(ChunkPopulateEvent event) {
        if (!config.chunkGenSafeguardEnabled) return;
        count(event.getChunk().getWorld().getName());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = false)
    public void onChunkLoad(ChunkLoadEvent event) {
        if (!config.chunkGenSafeguardEnabled) return;
        if (!event.isNewChunk()) return; // an existing chunk read from disk is not generation
        count(event.getChunk().getWorld().getName());
    }

    private void count(String world) {
        currentWindow.computeIfAbsent(world, k -> new AtomicInteger()).incrementAndGet();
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

    public void reset() {
        currentWindow.clear();
        lastRate.clear();
        ticksInWindow = 0;
    }
}
