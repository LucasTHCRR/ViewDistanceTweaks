package de.empireblocks.viewDistanceTweaks.engine;

import de.empireblocks.viewDistanceTweaks.config.VdtConfig;
import de.empireblocks.viewDistanceTweaks.util.MemoryMonitor;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.util.Vector;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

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
 * case — sustained fast travel — it adds noise rather than accuracy.
 *
 * Generation is off by default. With it on, this stops being a loader and becomes a second,
 * uncontrolled terrain generator driven by whoever is flying fastest — which is the very load
 * spike the rest of the plugin exists to contain. Pre-generation is the right tool for
 * unexplored terrain; see {@link PreGenerator}.
 */
public final class VectorPreloader {

    private final JavaPlugin plugin;
    private final VdtConfig  config;
    private final MsptTracker msptTracker;

    /** Where each tracked player was when we last sampled, to derive their movement vector. */
    private final Map<UUID, Location> lastSeen = new HashMap<>();

    private int tickCounter = 0;
    private boolean apiUnavailable = false;

    public VectorPreloader(JavaPlugin plugin, VdtConfig config, MsptTracker msptTracker) {
        this.plugin = plugin;
        this.config = config;
        this.msptTracker = msptTracker;
    }

    /** Called once per server tick from {@link DistanceEngine#tick()}. */
    public void tick() {
        if (!config.preloadEnabled || apiUnavailable) return;
        if (++tickCounter < Math.max(config.preloadTickInterval, 1)) return;
        tickCounter = 0;

        // Preloading is a comfort feature. It must be the first thing to go when the server
        // is under pressure, not something that competes with the distance engine's own
        // attempts to recover.
        if (msptTracker.getAverageMspt() > config.preloadPauseAboveMspt) return;
        if (config.memorySafeguardEnabled
                && MemoryMonitor.freePercent() < config.memoryMinFreePercent) return;

        int budget = config.preloadMaxChunksPerCycle;
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (budget <= 0) break;
            budget -= preloadFor(player, budget);
        }
    }

    /**
     * Loads chunks along one player's projected path.
     *
     * @return how much of the budget was spent
     */
    private int preloadFor(Player player, int budget) {
        Location now = player.getLocation();
        Location previous = lastSeen.put(player.getUniqueId(), now.clone());
        if (previous == null || !previous.getWorld().equals(now.getWorld())) return 0;

        // Blocks travelled since the last sample, converted to blocks per tick so the
        // threshold means the same thing regardless of how often this runs.
        double travelled = previous.distance(now);
        double perTick = travelled / Math.max(config.preloadTickInterval, 1);
        if (perTick < config.preloadMinSpeed) return 0;

        Vector direction = now.toVector().subtract(previous.toVector());
        if (direction.lengthSquared() < 1.0e-6) return 0;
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
        int spent = 0;
        int fromChunkX = now.getBlockX() >> 4;
        int fromChunkZ = now.getBlockZ() >> 4;

        for (int step = 1; step <= config.preloadLookaheadChunks && spent < budget; step++) {
            int cx = fromChunkX + (int) Math.round(direction.getX() * step);
            int cz = fromChunkZ + (int) Math.round(direction.getZ() * step);

            // Already resident: nothing to do, and no budget spent.
            if (world.isChunkLoaded(cx, cz)) continue;
            // Not yet generated and we are not allowed to generate — pre-generation's job.
            if (!config.preloadAllowGeneration && !world.isChunkGenerated(cx, cz)) continue;

            if (!request(world, cx, cz)) return spent;
            spent++;
        }
        return spent;
    }

    /** @return false if the server jar has no async chunk API, which disables the feature */
    private boolean request(World world, int cx, int cz) {
        try {
            world.getChunkAtAsync(cx, cz, config.preloadAllowGeneration);
            return true;
        } catch (Throwable t) {
            apiUnavailable = true;
            plugin.getLogger().warning("Predictive pre-loading needs Paper's async chunk API ("
                    + t.getClass().getSimpleName() + ") — the feature is now off for this session.");
            return false;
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
