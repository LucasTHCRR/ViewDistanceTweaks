package de.empireblocks.viewDistanceTweaks.engine;

import de.empireblocks.viewDistanceTweaks.config.VdtConfig;
import de.empireblocks.viewDistanceTweaks.util.MemoryMonitor;
import de.empireblocks.viewDistanceTweaks.util.SchedulerAdapter;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.util.Vector;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Loads chunks ahead of fast-moving players, so arriving somewhere never stalls the tick.
 *
 * What this does and does not do is worth stating plainly, because it is easy to oversell:
 * it makes chunks ready SERVER-side. It does not let anyone see further. The client still
 * receives only what its own view distance covers, so the visible result is the absence of
 * a hitch when a player arrives, not a wider horizon.
 *
 * The prediction runs off the movement vector rather than where the player is looking. That
 * is a deliberate departure from the obvious design: during elytra flight the look direction
 * swings around constantly while the flight path stays straight, and it is the path that
 * decides which chunks the server will need. Blending in the look direction is available for
 * the case where a player is about to turn, but it is off by default because on the main use
 * case - sustained fast travel - it adds noise rather than accuracy.
 *
 * Generation is off by default. With it on, this stops being a loader and becomes a second,
 * uncontrolled terrain generator driven by whoever is flying fastest - which is the very load
 * spike the rest of the plugin exists to contain. Pre-generation is the right tool for
 * unexplored terrain; see {@link PreGenerator}.
 */
public final class VectorPreloader {

    private final JavaPlugin plugin;
    private final VdtConfig  config;
    private final MsptTracker msptTracker;
    private final SchedulerAdapter scheduler;

    /**
     * Where each tracked player was when we last sampled, to derive their movement vector.
     *
     * Concurrent because on Folia each player's sample is taken on that player's own region
     * thread, so several threads write this map at once.
     */
    private final Map<UUID, Location> lastSeen = new ConcurrentHashMap<>();

    private int tickCounter = 0;
    private boolean apiUnavailable = false;
    /** Keeps a recurring transient chunk-request failure from filling the console. */
    private boolean warnedTransient = false;

    public VectorPreloader(JavaPlugin plugin, VdtConfig config, MsptTracker msptTracker,
                           SchedulerAdapter scheduler) {
        this.plugin = plugin;
        this.config = config;
        this.msptTracker = msptTracker;
        this.scheduler = scheduler;
    }

    /** Called once per server tick from {@link DistanceEngine#tick()}. */
    public void tick() {
        if (!config.preloadEnabled || apiUnavailable) return;
        if (++tickCounter < Math.max(config.preloadTickInterval, 1)) return;
        tickCounter = 0;

        // Preloading is a comfort feature. It must be the first thing to go when the server
        // is under pressure, not something that competes with the distance engine's own
        // attempts to recover.
        // FIX: these two used to return with the position samples left standing. A player's
        // vector is derived from the gap between their last sample and this one, and the
        // speed from that gap divided by preload-tick-interval alone - so the first cycle
        // after a pause measured however far everyone had travelled during the whole pause
        // against a single interval. Somebody who had walked away and stopped read as flying,
        // and the direction pointed along a path they had already finished, which is the one
        // case where preloading requests chunks nobody is heading for. Dropping the samples
        // makes the next cycle re-seed instead (previous == null returns without acting).
        if (msptTracker.getAverageMspt() > config.preloadPauseAboveMspt) {
            lastSeen.clear();
            return;
        }
        if (config.memorySafeguardEnabled
                && MemoryMonitor.freePercent() < config.memoryMinFreePercent) {
            lastSeen.clear();
            return;
        }

        // FIX (Folia): every line of preloadFor() reads state that belongs to one player's
        // region - their location first of all - and then asks for chunks near them. Run
        // from the global thread, Location#getWorld and the chunk calls below reach across
        // regions; on Paper this dispatches inline, so nothing changes there.
        //
        // FIX: the shared budget used to be handed to every player and spent inside their
        // task. On Folia none of those tasks have run by the time the loop has dispatched
        // them all, so every online player saw the full budget and max-chunks-per-cycle
        // stopped being a cap at all: forty players with lookahead-chunks 4 could submit
        // 160 requests in a cycle configured for 8. Each player's share is taken out of the
        // pool up front instead, and whatever they do not spend goes back - so a player who
        // is standing still still costs nothing, and the total can no longer be exceeded.
        AtomicInteger pool = new AtomicInteger(config.preloadMaxChunksPerCycle);
        for (Player player : Bukkit.getOnlinePlayers()) {
            int share = reserve(pool, config.preloadLookaheadChunks);
            if (share <= 0) break;
            AtomicInteger own = new AtomicInteger(share);
            // A refused dispatch never runs the finally below, so its share would be lost
            // from the pool for the rest of the cycle and every player behind this one
            // would preload less than the config allows. Returned here instead.
            boolean accepted = scheduler.runForPlayerNow(player, () -> {
                try {
                    if (player.isOnline()) preloadFor(player, own);
                } finally {
                    pool.addAndGet(own.getAndSet(0));   // give back what was not needed
                }
            });
            if (!accepted) pool.addAndGet(own.getAndSet(0));
        }
    }

    /** Takes up to {@code want} out of the shared pool, or less if that is all there is. */
    private static int reserve(AtomicInteger pool, int want) {
        while (true) {
            int available = pool.get();
            if (available <= 0) return 0;
            int take = Math.min(available, want);
            if (pool.compareAndSet(available, available - take)) return take;
        }
    }

    /**
     * Loads chunks along one player's projected path.
     *
     * Runs on the player's own region thread - see the dispatch in {@link #tick()}.
     */
    private void preloadFor(Player player, AtomicInteger budget) {
        Location now = player.getLocation();
        Location previous = lastSeen.put(player.getUniqueId(), now.clone());
        if (previous == null) return;

        // FIX: a Location holds only a weak reference to its World, and Location#getWorld()
        // throws once that reference is cleared. Reading it off the stored sample therefore
        // threw IllegalArgumentException("World unloaded") for any player whose last-known
        // world had since been unloaded - minigame arenas and plot worlds, the exact case
        // DistanceEngine#forgetWorld() was written for, except that forgetWorld() clears the
        // engine's per-world maps and never touches this one, which is keyed by player.
        // The throw escaped tick() and skipped everything after this call in
        // DistanceEngine#tick() - override expiry, per-player overrides and every world
        // check - on every tick, so the whole engine stopped with only a stack trace to
        // show for it. The put() above has already replaced the stale sample, so returning
        // here also clears the condition instead of repeating it next cycle.
        if (!previous.isWorldLoaded()) return;
        if (!now.getWorld().equals(previous.getWorld())) return;

        // Blocks travelled since the last sample, converted to blocks per tick so the
        // threshold means the same thing regardless of how often this runs.
        double travelled = previous.distance(now);
        double perTick = travelled / Math.max(config.preloadTickInterval, 1);
        if (perTick < config.preloadMinSpeed) return;

        Vector direction = now.toVector().subtract(previous.toVector());
        if (direction.lengthSquared() < 1.0e-6) return;
        direction = direction.normalize();

        if (config.preloadBlendLookDirection) {
            // Half weight, so a player glancing sideways nudges the prediction instead of
            // throwing it away entirely.
            Vector look = now.getDirection().setY(0);
            if (look.lengthSquared() > 1.0e-6) {
                direction = direction.add(look.normalize().multiply(0.5)).normalize();
            }
        }

        World world = now.getWorld();
        int fromChunkX = now.getBlockX() >> 4;
        int fromChunkZ = now.getBlockZ() >> 4;

        int lastCx = Integer.MIN_VALUE;
        int lastCz = Integer.MIN_VALUE;

        for (int step = 1; step <= config.preloadLookaheadChunks && budget.get() > 0; step++) {
            int cx = fromChunkX + (int) Math.round(direction.getX() * step);
            int cz = fromChunkZ + (int) Math.round(direction.getZ() * step);

            // FIX: rounding a normalised vector lands on the same chunk for consecutive
            // steps on any path that is not axis-aligned - a 45° flight repeats roughly
            // every third step. The repeat is not caught by anything downstream, because
            // the request from the previous step has not completed yet, so it was submitted
            // a second time and charged to the budget twice.
            if (cx == lastCx && cz == lastCz) continue;
            lastCx = cx;
            lastCz = cz;

            // FIX (Folia): this used to gate the request on isChunkLoaded() and
            // isChunkGenerated(). The second one blocks the calling thread inside
            // CraftWorld - on Folia it parks the region thread on a future that only that
            // same thread could complete, which froze the server outright (the watchdog
            // reported the global region gone for 30s and it never came back).
            //
            // Neither check is needed. getChunkAtAsync(x, z, false) IS the existence
            // check: it completes with the chunk if it exists and with null if it would
            // have to be generated, without blocking anyone and without generating
            // anything. An already-loaded chunk completes immediately. So the single
            // async call below expresses exactly what the two checks did, on both
            // platforms, and cannot stall a thread.
            if (apiUnavailable) return;
            request(world, cx, cz);
            budget.decrementAndGet();
        }
    }

    /**
     * Asks for one chunk, from the thread allowed to ask for it.
     *
     * The player's own region does not necessarily own the chunks ahead of them - that is
     * the whole point of looking ahead - so the request is routed to the owning region
     * rather than issued from wherever the path happened to be computed. Inline on Paper.
     */
    private void request(World world, int cx, int cz) {
        scheduler.runForChunk(world, cx, cz, () -> requestNow(world, cx, cz));
    }

    private void requestNow(World world, int cx, int cz) {
        try {
            world.getChunkAtAsync(cx, cz, config.preloadAllowGeneration);
        } catch (NoSuchMethodError | UnsupportedOperationException e) {
            // The API genuinely is not there. Retrying costs a throw per chunk per cycle
            // forever, so stand down for the session.
            apiUnavailable = true;
            plugin.getLogger().warning("Predictive pre-loading needs Paper's async chunk API ("
                    + e.getClass().getSimpleName() + ") - the feature is now off for this session.");
        } catch (Throwable t) {
            // FIX: this used to share the branch above, so one refused chunk request
            // disabled pre-loading for the rest of the session and reported a missing API
            // whatever had actually gone wrong. A single failure is not evidence about the
            // API - drop this player's path for the cycle and try again on the next one.
            if (!warnedTransient) {
                warnedTransient = true;
                plugin.getLogger().warning("Predictive pre-loading could not request chunk "
                        + cx + "," + cz + " (" + t + "). Skipping this cycle; further"
                        + " occurrences of this kind are not logged.");
            }
        }
    }

    /** Drops a disconnected player so the position map does not grow without bound. */
    public void forget(UUID playerId) {
        lastSeen.remove(playerId);
    }

    public void clear() {
        lastSeen.clear();
    }
}
