package de.empireblocks.viewDistanceTweaks.engine;

import de.empireblocks.viewDistanceTweaks.config.VdtConfig;
import org.bukkit.entity.Player;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Decides whether a player's connection is bad enough to throttle their personal distances.
 *
 * A single high reading does not trip this - ping jitters, and a lag spike that clears
 * itself a moment later would otherwise flap the player's view distance every sample. The
 * threshold has to hold for checks-before-throttle consecutive samples first. Recovery is
 * immediate: the moment a sample comes back under the threshold the streak resets and the
 * throttle lifts on the very next apply cycle - the same "give it back fast" asymmetry the
 * distance engine's own climb defaults use.
 *
 * {@link #sample} mutates a per-player streak counter, so it must be called exactly once per
 * player per refresh cycle. It is called from {@link PlayerSnapshot#refresh()}, which already
 * dispatches to each player's own region thread and already runs on exactly that cadence for
 * the same reason AFK state does - see the class comment there.
 */
public final class PingTracker {

    private final VdtConfig config;
    private final Map<UUID, Integer> badStreak = new ConcurrentHashMap<>();

    PingTracker(VdtConfig config) {
        this.config = config;
    }

    boolean sample(Player player) {
        if (!config.pingThrottleEnabled) return false;

        int ping;
        try {
            ping = player.getPing();
        } catch (Throwable t) {
            return false; // not a Paper server, or the API moved - never guess "bad connection"
        }

        UUID id = player.getUniqueId();
        if (ping >= config.pingThresholdMs) {
            int streak = badStreak.merge(id, 1, Integer::sum);
            return streak >= config.pingChecksBeforeThrottle;
        }
        badStreak.remove(id);
        return false;
    }

    void forget(UUID id) {
        badStreak.remove(id);
    }
}
