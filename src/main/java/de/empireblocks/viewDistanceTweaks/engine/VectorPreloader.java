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

/** Loads chunks ahead of fast-moving players so arriving never stalls the tick. */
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

        // First thing to go under pressure. Samples are dropped, not kept: measuring across
        // a pause divides the whole pause by one interval and reads a stopped player as
        // flying, along a path they already finished.
        if (msptTracker.getAverageMspt() > config.preloadPauseAboveMspt) {
            lastSeen.clear();
            return;
        }
        if (config.memorySafeguardEnabled
                && MemoryMonitor.freePercent() < config.memoryMinFreePercent) {
            lastSeen.clear();
            return;
        }

        // preloadFor() reads one player's region state, so it runs on their thread. Inline
        // on Paper.
        //
        // Each share comes out of the pool up front and unspent budget goes back. Spending
        // it inside the task meant every player saw the full budget on Folia, since none of
        // them had run by the time the loop finished dispatching.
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

        // Location holds a weak reference to its World and getWorld() throws once it is
        // cleared. That escaped tick() and took the whole engine down with it. The put()
        // above already replaced the stale sample, so returning here clears the condition.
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

            // Rounding a normalised vector lands on the same chunk for consecutive
            // steps on any path that is not axis-aligned - a 45° flight repeats roughly
            // every third step. The repeat is not caught by anything downstream, because
            // the request from the previous step has not completed yet, so it was submitted
            // a second time and charged to the budget twice.
            if (cx == lastCx && cz == lastCz) continue;
            lastCx = cx;
            lastCz = cz;

            // No isChunkLoaded/isChunkGenerated gate: the second blocks inside CraftWorld
            // and froze Folia's region thread outright. getChunkAtAsync(x, z, false) IS the
            // existence check - null if it would have to be generated, immediate if loaded.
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
            // This used to share the branch above, so one refused chunk request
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
