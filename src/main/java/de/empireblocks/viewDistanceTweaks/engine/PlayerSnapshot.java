package de.empireblocks.viewDistanceTweaks.engine;

import de.empireblocks.viewDistanceTweaks.util.SchedulerAdapter;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Where every online player is, read from the thread allowed to read it. */
public final class PlayerSnapshot {

    /** One player's last reported position, in chunk coordinates. */
    public record Snap(UUID id, String world, int chunkX, int chunkZ, boolean afk,
                       boolean pingThrottled, int clientViewDistance) {}

    private final SchedulerAdapter scheduler;
    private final AfkTracker afkTracker;
    private final PingTracker pingTracker;

    private final Map<UUID, Snap> snaps = new ConcurrentHashMap<>();

    public PlayerSnapshot(SchedulerAdapter scheduler, AfkTracker afkTracker, PingTracker pingTracker) {
        this.scheduler = scheduler;
        this.afkTracker = afkTracker;
        this.pingTracker = pingTracker;
    }

    /**
     * Asks every online player's region to report that player's position and idle state.
     *
     * Called on the global refresh interval, never per tick: on Folia this is one task per
     * online player, and their cost is only worth paying at the cadence the results are
     * actually read at.
     */
    public void refresh() {
        // Players who logged off between two refreshes would otherwise keep their last
        // position forever, and a stale entry is worse than a missing one - it would let a
        // world's cluster include somebody who is not there.
        snaps.keySet().removeIf(id -> Bukkit.getPlayer(id) == null);

        for (Player player : Bukkit.getOnlinePlayers()) {
            scheduler.runForPlayerNow(player, () -> {
                if (!player.isOnline()) return;
                try {
                    Location loc = player.getLocation();
                    snaps.put(player.getUniqueId(), new Snap(
                            player.getUniqueId(),
                            loc.getWorld().getName(),
                            loc.getBlockX() >> 4,
                            loc.getBlockZ() >> 4,
                            afkTracker.isAfk(player),
                            pingTracker.sample(player),
                            clientViewDistanceOf(player)));
                } catch (Throwable ignored) {
                    // A player who left mid-task, or a server that refuses the read. Their
                    // old entry is dropped above on the next refresh either way.
                }
            });
        }
    }

    /**
     * What the client told the server it will actually render, or 0 if it never said.
     *
     * Paper API, and a client is free to report nonsense, so anything outside Minecraft's
     * own bounds is treated as "unknown" rather than believed.
     */
    private static int clientViewDistanceOf(Player player) {
        try {
            int reported = player.getClientViewDistance();
            return reported >= 2 && reported <= 32 ? reported : 0;
        } catch (Throwable notPaper) {
            return 0;
        }
    }

    /**
     * The largest client view distance in this world, or 0 if nobody reported one.
     *
     * The maximum rather than an average: the server has to satisfy the player who renders
     * the most, and anyone below that is already covered.
     */
    public int maxClientViewDistance(String worldName) {
        int max = 0;
        for (Snap s : snaps.values()) {
            if (s.world().equals(worldName) && s.clientViewDistance() > max) {
                max = s.clientViewDistance();
            }
        }
        return max;
    }

    /** Everyone last seen in this world. */
    public List<Snap> inWorld(String worldName) {
        List<Snap> out = new ArrayList<>();
        for (Snap s : snaps.values()) {
            if (s.world().equals(worldName)) out.add(s);
        }
        return out;
    }

    /** How many players were idle when last asked - for /vdt status and bStats. */
    public int countIn(String worldName) {
        int n = 0;
        for (Snap s : snaps.values()) {
            if (s.world().equals(worldName)) n++;
        }
        return n;
    }

    public int countAfk() {
        int n = 0;
        for (Snap s : snaps.values()) {
            if (s.afk()) n++;
        }
        return n;
    }

    /** Which world this player was last seen in, or null if never sampled. */
    public String worldOf(UUID id) {
        Snap s = snaps.get(id);
        return s == null ? null : s.world();
    }

    /** Whether this player was idle when their region last reported in. */
    public boolean isAfk(UUID id) {
        Snap s = snaps.get(id);
        return s != null && s.afk();
    }

    /** How many players had a bad-enough connection when last asked - for /vdt status. */
    public int countPingThrottled() {
        int n = 0;
        for (Snap s : snaps.values()) {
            if (s.pingThrottled()) n++;
        }
        return n;
    }

    /** Whether this player's connection was throttled when their region last reported in. */
    public boolean isPingThrottled(UUID id) {
        Snap s = snaps.get(id);
        return s != null && s.pingThrottled();
    }

    public void forget(UUID id) {
        snaps.remove(id);
        pingTracker.forget(id);
    }

    public void clear() {
        snaps.clear();
    }
}
