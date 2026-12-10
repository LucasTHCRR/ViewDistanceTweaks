package dev.paperstream.viewdistancetweaks.engine;

import dev.paperstream.viewdistancetweaks.config.VdtConfig;
import org.bukkit.entity.Player;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Decides whether a player's connection is bad enough to throttle their personal distances. */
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
