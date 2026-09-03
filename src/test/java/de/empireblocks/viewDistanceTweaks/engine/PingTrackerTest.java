package de.empireblocks.viewDistanceTweaks.engine;

import de.empireblocks.viewDistanceTweaks.config.VdtConfig;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The debounce behind ping-throttling: a single bad reading must not flap a player's
 * distance, and a good one must lift the throttle immediately.
 */
class PingTrackerTest {

    private VdtConfig config;
    private PingTracker tracker;
    private final UUID id = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        config = new VdtConfig();
        config.pingThrottleEnabled = true;
        config.pingThresholdMs = 200;
        config.pingChecksBeforeThrottle = 3;
        tracker = new PingTracker(config);
    }

    private Player playerWithPing(int ping) {
        return (Player) Proxy.newProxyInstance(
                Player.class.getClassLoader(), new Class<?>[]{Player.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getPing"     -> ping;
                    case "getUniqueId" -> id;
                    case "hashCode"    -> id.hashCode();
                    case "equals"      -> proxy == args[0];
                    case "toString"    -> "Player[laggy]";
                    default -> throw new UnsupportedOperationException(
                            "test stub has no answer for Player." + method.getName());
                });
    }

    @Test
    @DisplayName("disabled never throttles, however bad the ping")
    void disabledNeverThrottles() {
        config.pingThrottleEnabled = false;
        for (int i = 0; i < 10; i++) assertFalse(tracker.sample(playerWithPing(999)));
    }

    @Test
    @DisplayName("a single bad reading does not throttle")
    void oneBadSampleIsNotEnough() {
        assertFalse(tracker.sample(playerWithPing(500)));
    }

    @Test
    @DisplayName("checks-before-throttle consecutive bad readings do throttle")
    void sustainedBadPingThrottles() {
        assertFalse(tracker.sample(playerWithPing(500)));
        assertFalse(tracker.sample(playerWithPing(500)));
        assertTrue(tracker.sample(playerWithPing(500)), "the third consecutive bad sample crosses the default of 3");
    }

    @Test
    @DisplayName("a good sample in between resets the streak")
    void aGoodSampleResetsTheStreak() {
        assertFalse(tracker.sample(playerWithPing(500)));
        assertFalse(tracker.sample(playerWithPing(500)));
        assertFalse(tracker.sample(playerWithPing(50)), "under the threshold - the streak must not survive this");
        assertFalse(tracker.sample(playerWithPing(500)));
        assertFalse(tracker.sample(playerWithPing(500)), "only two bad samples since the reset");
    }

    @Test
    @DisplayName("recovery is immediate: the next good sample lifts an active throttle")
    void recoveryIsImmediate() {
        assertFalse(tracker.sample(playerWithPing(500)));
        assertFalse(tracker.sample(playerWithPing(500)));
        assertTrue(tracker.sample(playerWithPing(500)), "now throttled");

        assertFalse(tracker.sample(playerWithPing(50)), "one good sample lifts it on the spot");
    }

    @Test
    @DisplayName("a reading exactly at the threshold counts as bad")
    void boundaryReadingCountsAsBad() {
        assertFalse(tracker.sample(playerWithPing(200)));
        assertFalse(tracker.sample(playerWithPing(200)));
        assertTrue(tracker.sample(playerWithPing(200)), "200 is >= the 200ms threshold");
    }

    @Test
    @DisplayName("forgetting a player drops their streak, so a rejoin starts clean")
    void forgetDropsTheStreak() {
        assertFalse(tracker.sample(playerWithPing(500)));
        assertFalse(tracker.sample(playerWithPing(500)));
        tracker.forget(id);
        assertFalse(tracker.sample(playerWithPing(500)), "the streak was reset to zero, not two");
    }
}
