package de.empireblocks.viewDistanceTweaks.engine;

import de.empireblocks.viewDistanceTweaks.BukkitStubs;
import de.empireblocks.viewDistanceTweaks.config.VdtConfig;
import de.empireblocks.viewDistanceTweaks.util.SchedulerAdapter;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.permissions.PermissionAttachmentInfo;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * The priority chain a per-player distance is resolved through: an explicit fixed permission
 * always wins, and between the two automatic throttles the more restrictive (smaller)
 * distance wins - enabling one must never raise what the other already set.
 *
 * This is exactly the kind of decision that is easy to get backwards silently: swapping the
 * comparison would still throttle players, just to the wrong distances, with no error or log
 * line to say so.
 */
class PingVsAfkPriorityTest {

    private static final World WORLD = BukkitStubs.world("world", 12, 12, 1);
    private final UUID id = UUID.randomUUID();

    private VdtConfig baseConfig() {
        VdtConfig config = new VdtConfig();
        config.perPlayerFixedViewEnabled = true;
        config.perPlayerFixedViewPermPrefix = "viewdistancetweaks.fixed.";
        config.afkThrottleEnabled = true;
        // A bare `new VdtConfig()` never ran load(), so afkTimeMinutes defaults to Java's 0 -
        // and Duration.ZERO.toMinutes() >= 0 reads as AFK. Set explicitly, matching what
        // load() would give a fresh install, so "not idle" in this test means what it says.
        config.afkTimeMinutes = 5;
        config.afkViewDistance = 6;
        config.pingThrottleEnabled = true;
        config.pingViewDistance = 6;
        return config;
    }

    private DistanceEngine engine(VdtConfig config) {
        return new DistanceEngine(null, config, new MsptTracker(config), new SchedulerAdapter(null));
    }

    /** Seeds the world/ping-throttled state applyNow() reads from the snapshot. */
    @SuppressWarnings("unchecked")
    private void seedSnapshot(DistanceEngine engine, boolean pingThrottled) throws Exception {
        PlayerSnapshot snapshot = engine.playerSnapshot();
        Field f = PlayerSnapshot.class.getDeclaredField("snaps");
        f.setAccessible(true);
        ((Map<UUID, PlayerSnapshot.Snap>) f.get(snapshot))
                .put(id, new PlayerSnapshot.Snap(id, "world", 0, 0, false, pingThrottled));
    }

    private Player player(boolean afk, Set<PermissionAttachmentInfo> permissions) {
        return (Player) Proxy.newProxyInstance(
                Player.class.getClassLoader(), new Class<?>[]{Player.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getUniqueId"           -> id;
                    case "isOnline"              -> true;
                    case "getWorld"              -> WORLD;
                    case "getIdleDuration"       -> afk ? Duration.ofMinutes(10) : Duration.ZERO;
                    case "getEffectivePermissions" -> permissions;
                    case "setViewDistance", "setSimulationDistance" -> null;
                    case "hashCode" -> id.hashCode();
                    case "equals"   -> proxy == args[0];
                    case "toString" -> "Player[test]";
                    default -> throw new UnsupportedOperationException(
                            "test stub has no answer for Player." + method.getName());
                });
    }

    private PermissionAttachmentInfo fixedPermission(Player player, int value) {
        return new PermissionAttachmentInfo(player, "viewdistancetweaks.fixed." + value, null, true);
    }

    // getActiveFixedOverrides() (the /vdt status --fixed path) needs Player#getName() and a
    // snapshot-recorded world, neither of which this test cares about - what is under test is
    // the priority decision itself, so it is driven through PerPlayerOverride directly instead.
    private DistanceEngine.OverrideSource sourceOf(DistanceEngine engine, Player player) throws Exception {
        Field fixedViewField = DistanceEngine.class.getDeclaredField("fixedView");
        fixedViewField.setAccessible(true);
        Object fixedView = fixedViewField.get(engine);

        java.lang.reflect.Method apply = fixedView.getClass().getDeclaredMethod("apply", Player.class, boolean.class);
        apply.setAccessible(true);
        apply.invoke(fixedView, player, true);

        java.lang.reflect.Method overrideSource = fixedView.getClass().getDeclaredMethod("overrideSource", Player.class);
        overrideSource.setAccessible(true);
        return (DistanceEngine.OverrideSource) overrideSource.invoke(fixedView, player);
    }

    private Integer appliedValue(DistanceEngine engine, Player player) throws Exception {
        Field fixedViewField = DistanceEngine.class.getDeclaredField("fixedView");
        fixedViewField.setAccessible(true);
        Object fixedView = fixedViewField.get(engine);
        java.lang.reflect.Method m = fixedView.getClass().getDeclaredMethod("appliedValueIfOverridden", Player.class);
        m.setAccessible(true);
        return (Integer) m.invoke(fixedView, player);
    }

    @Test
    @DisplayName("an explicit fixed permission wins over both automatic throttles")
    void permissionWinsOverBoth() throws Exception {
        VdtConfig config = baseConfig();
        DistanceEngine engine = engine(config);
        seedSnapshot(engine, true);

        Set<PermissionAttachmentInfo> perms = new HashSet<>();
        Player player = player(true, perms);
        perms.add(fixedPermission(player, 20));

        assertEquals(DistanceEngine.OverrideSource.PERMISSION, sourceOf(engine, player));
        assertEquals(20, appliedValue(engine, player));
    }

    @Test
    @DisplayName("AFK alone applies the AFK distance")
    void afkOnlyAppliesAfkValue() throws Exception {
        VdtConfig config = baseConfig();
        DistanceEngine engine = engine(config);
        seedSnapshot(engine, false);
        Player player = player(true, Set.of());

        assertEquals(DistanceEngine.OverrideSource.AFK, sourceOf(engine, player));
        assertEquals(config.afkViewDistance, appliedValue(engine, player));
    }

    @Test
    @DisplayName("bad ping alone applies the ping distance")
    void pingOnlyAppliesPingValue() throws Exception {
        VdtConfig config = baseConfig();
        DistanceEngine engine = engine(config);
        seedSnapshot(engine, true);
        Player player = player(false, Set.of());

        assertEquals(DistanceEngine.OverrideSource.PING, sourceOf(engine, player));
        assertEquals(config.pingViewDistance, appliedValue(engine, player));
    }

    @Test
    @DisplayName("with both active, the smaller (more restrictive) distance wins - ping tighter here")
    void bothActiveTheSmallerDistanceWinsPingTighter() throws Exception {
        VdtConfig config = baseConfig();
        config.afkViewDistance  = 8;
        config.pingViewDistance = 4;
        DistanceEngine engine = engine(config);
        seedSnapshot(engine, true);
        Player player = player(true, Set.of());

        assertEquals(DistanceEngine.OverrideSource.PING, sourceOf(engine, player),
                "ping's 4 is more restrictive than AFK's 8");
        assertEquals(4, appliedValue(engine, player));
    }

    @Test
    @DisplayName("with both active, the smaller distance wins - AFK tighter here")
    void bothActiveTheSmallerDistanceWinsAfkTighter() throws Exception {
        VdtConfig config = baseConfig();
        config.afkViewDistance  = 4;
        config.pingViewDistance = 8;
        DistanceEngine engine = engine(config);
        seedSnapshot(engine, true);
        Player player = player(true, Set.of());

        assertEquals(DistanceEngine.OverrideSource.AFK, sourceOf(engine, player),
                "AFK's 4 is more restrictive than ping's 8");
        assertEquals(4, appliedValue(engine, player));
    }

    @Test
    @DisplayName("neither throttle active and no permission leaves the player unoverridden")
    void neitherActiveMeansNoOverride() throws Exception {
        VdtConfig config = baseConfig();
        DistanceEngine engine = engine(config);
        seedSnapshot(engine, false);
        Player player = player(false, Set.of());

        assertNull(sourceOf(engine, player));
        assertNull(appliedValue(engine, player));
    }
}
