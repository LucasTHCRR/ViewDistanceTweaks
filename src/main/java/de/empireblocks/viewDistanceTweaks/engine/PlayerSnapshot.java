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

/**
 * Where every online player is, and whether they are idle - read from the thread that is
 * allowed to read it.
 *
 * Two features need to look at all players at once: density scaling clusters their
 * positions, and complexity weighting samples the chunks around them. Both used to call
 * {@code player.getLocation()} straight from the global check cycle. On Paper that is the
 * main thread and perfectly fine. On Folia a player belongs to a region, their position may
 * only be read from that region's thread, and a world's players can be spread across as
 * many regions as there are players - so there is no single thread from which the old code
 * could ever have been correct.
 *
 * A cross-region question cannot be answered synchronously, so it is not asked that way.
 * Each player's own region reports where they are, into this map; the check cycle then
 * works from the map. The cost is that the figures are up to one refresh interval old
 * (30 seconds out of the box), which is the same age as the MSPT average the engine already
 * makes its decisions on, and far shorter than the several minutes of confirmation delay
 * that follow.
 *
 * On Paper every dispatch runs inline, so the map is filled before {@link #refresh} returns
 * and nothing is stale at all.
 *
 * The ping-throttle reading rides along here rather than being asked for fresh wherever it
 * is needed, unlike AFK state: {@link PingTracker#sample} mutates a debounce counter and may
 * only run once per player per cycle, and this is the one place that already calls into every
 * online player's own thread on exactly that cadence.
 */
public final class PlayerSnapshot {

    /** One player's last reported position, in chunk coordinates. */
    public record Snap(UUID id, String world, int chunkX, int chunkZ, boolean afk, boolean pingThrottled) {}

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
                            pingTracker.sample(player)));
                } catch (Throwable ignored) {
                    // A player who left mid-task, or a server that refuses the read. Their
                    // old entry is dropped above on the next refresh either way.
                }
            });
        }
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
