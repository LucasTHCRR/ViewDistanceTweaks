package de.empireblocks.viewDistanceTweaks;

import de.empireblocks.viewDistanceTweaks.config.VdtConfig;
import de.empireblocks.viewDistanceTweaks.engine.MsptTracker;
import de.empireblocks.viewDistanceTweaks.engine.VectorPreloader;
import de.empireblocks.viewDistanceTweaks.util.SchedulerAdapter;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The path the pre-loader actually walks for one moving player.
 *
 * Both cases here were live bugs that the rest of the suite could not see, because every
 * other test drives pure arithmetic and these only appear once the real method runs against
 * a World: a diagonal flight paid for the same chunk twice, and a player whose previous
 * world had been unloaded threw out of tick() and stopped the whole engine.
 */
class VectorPreloaderPathTest {

    /** World UIDs the stubbed server still considers loaded. */
    private static final Set<UUID> LOADED = new HashSet<>();

    /** Every (x,z) handed to getChunkAtAsync since the last reset, in order. */
    private final List<String> requested = new ArrayList<>();

    private VdtConfig config;
    private VectorPreloader preloader;
    private Method preloadFor;

    @BeforeAll
    static void installServer() throws Exception {
        // Location#isWorldLoaded() asks the server whether the world is still registered,
        // which is the whole point of using it — it reports an unload immediately instead of
        // waiting for the weak reference to be collected.
        Server server = (Server) Proxy.newProxyInstance(
                Server.class.getClassLoader(),
                new Class<?>[]{Server.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getWorld" -> (args[0] instanceof UUID uid && LOADED.contains(uid))
                            ? worldByUid(uid) : null;
                    // Bukkit.setServer() announces itself through this before returning.
                    case "getLogger" -> java.util.logging.Logger.getLogger("VdtTestServer");
                    case "getName", "getVersion", "getBukkitVersion" -> "test";
                    case "hashCode" -> 1;
                    case "equals"   -> proxy == args[0];
                    case "toString" -> "TestServer";
                    default -> throw new UnsupportedOperationException(
                            "test stub has no answer for Server." + method.getName());
                });
        // Not Bukkit.setServer(): that logs a version banner sourced from Paper's
        // ServerBuildInfo service, which only resolves inside a real server jar.
        java.lang.reflect.Field field = Bukkit.class.getDeclaredField("server");
        field.setAccessible(true);
        field.set(null, server);
    }

    private static final java.util.Map<UUID, World> WORLDS = new java.util.HashMap<>();

    private static World worldByUid(UUID uid) {
        return WORLDS.get(uid);
    }

    /**
     * A World that records async chunk requests and reports every chunk as generated but
     * not resident, so the pre-loader always has a reason to ask for it.
     */
    private World world(String name) {
        UUID uid = UUID.randomUUID();
        World world = (World) Proxy.newProxyInstance(
                World.class.getClassLoader(),
                new Class<?>[]{World.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getName"          -> name;
                    case "getUID"           -> uid;
                    case "isChunkLoaded"    -> false;
                    case "isChunkGenerated" -> true;
                    case "getChunkAtAsync"  -> {
                        requested.add(args[0] + "," + args[1]);
                        yield CompletableFuture.completedFuture(null);
                    }
                    case "hashCode" -> uid.hashCode();
                    case "equals"   -> proxy == args[0];
                    case "toString" -> "World[" + name + "]";
                    default -> throw new UnsupportedOperationException(
                            "test stub has no answer for World." + method.getName());
                });
        WORLDS.put(uid, world);
        LOADED.add(uid);
        return world;
    }

    /** A Player whose location the test moves between calls. */
    private Player player(Location[] holder) {
        UUID id = UUID.randomUUID();
        return (Player) Proxy.newProxyInstance(
                Player.class.getClassLoader(),
                new Class<?>[]{Player.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getLocation"  -> holder[0].clone();
                    case "getUniqueId"  -> id;
                    case "hashCode"     -> id.hashCode();
                    case "equals"       -> proxy == args[0];
                    case "toString"     -> "Player[test]";
                    default -> throw new UnsupportedOperationException(
                            "test stub has no answer for Player." + method.getName());
                });
    }

    @BeforeEach
    void setUp() throws Exception {
        requested.clear();
        config = new VdtConfig();
        config.preloadTickInterval     = 1;
        config.preloadMinSpeed         = 0.5;
        config.preloadLookaheadChunks  = 8;
        config.preloadBlendLookDirection = false;
        config.preloadAllowGeneration  = false;

        preloader = new VectorPreloader(null, config, new MsptTracker(config), new SchedulerAdapter(null));
        preloadFor = VectorPreloader.class.getDeclaredMethod("preloadFor", Player.class, AtomicInteger.class);
        preloadFor.setAccessible(true);
    }

    /**
     * Drives one pass and reports how much budget it spent.
     *
     * preloadFor() takes the shared budget as an AtomicInteger now, because on Folia each
     * player's pass runs on that player's own region thread and several of them decrement
     * it at once. What the test asserts is unchanged: how many chunks this one pass paid for.
     */
    private int preload(Player player, int budget) throws Exception {
        AtomicInteger remaining = new AtomicInteger(budget);
        preloadFor.invoke(preloader, player, remaining);
        return budget - remaining.get();
    }

    @Test
    @DisplayName("a diagonal flight never pays for the same chunk twice")
    void diagonalPathRequestsEachChunkOnce() throws Exception {
        World world = world("flightworld");
        Location[] at = {new Location(world, 0, 64, 0)};
        Player player = player(at);

        // First call only records where the player is; there is no vector yet.
        assertEquals(0, preload(player, 100));
        assertTrue(requested.isEmpty(), "no vector, so nothing to predict");

        // Straight 45°, the case that rounds two consecutive steps onto one chunk.
        at[0] = new Location(world, 100, 64, 100);
        int spent = preload(player, 100);

        assertEquals(new LinkedHashSet<>(requested).size(), requested.size(),
                "the same chunk was requested more than once: " + requested);
        assertEquals(requested.size(), spent, "budget spent must match chunks actually requested");
        assertTrue(spent > 0, "a 45° flight should still predict chunks");
        assertTrue(spent < config.preloadLookaheadChunks,
                "rounding must collapse some steps onto a shared chunk, or this test proves nothing");
    }

    @Test
    @DisplayName("a sample whose world has been unloaded is dropped, not read")
    void unloadedPreviousWorldIsNotDereferenced() throws Exception {
        World arena = world("arena");
        Location[] at = {new Location(arena, 0, 64, 0)};
        Player player = player(at);

        preload(player, 100); // seed lastSeen with a sample in the arena

        // The arena is unloaded while the player is still tracked in it, as a minigame does
        // between rounds. Location#getWorld() still hands back the object here — the weak
        // reference has not been collected yet — so a check that only compares worlds sees
        // nothing wrong and carries on predicting chunks for a world the server has dropped.
        // On a real server the same reference eventually clears and getWorld() throws
        // outright, taking DistanceEngine#tick() with it. isWorldLoaded() catches both.
        LOADED.remove(arena.getUID());
        at[0] = new Location(arena, 100, 64, 100);

        int spent = assertDoesNotThrow(() -> preload(player, 100),
                "reading the world off a stale sample must not escape into tick()");
        assertEquals(0, spent, "an unloaded world must end the player's path");
        assertTrue(requested.isEmpty(),
                "nothing may be requested for a world the server no longer has: " + requested);
    }

    @SuppressWarnings("unchecked")
    private java.util.Map<UUID, Location> lastSeen() throws Exception {
        java.lang.reflect.Field f = VectorPreloader.class.getDeclaredField("lastSeen");
        f.setAccessible(true);
        return (java.util.Map<UUID, Location>) f.get(preloader);
    }

    /**
     * A pause has to end the tracking, not freeze it.
     *
     * Speed is (distance since the last sample) / preload-tick-interval, so a gate that
     * returns with the samples left standing charges however far everybody travelled during
     * the entire pause against one interval. The first cycle afterwards then reads a player
     * who walked off and stopped as flying, along a vector pointing down a path they already
     * finished — chunk requests for ground nobody is heading for, at exactly the moment the
     * server was too busy to preload in the first place.
     */
    @Test
    @DisplayName("a pause drops the position samples instead of measuring across it")
    void pausingClearsTrackedPositions() throws Exception {
        World world = world("busyworld");
        Location[] at = {new Location(world, 0, 64, 0)};
        Player player = player(at);

        preload(player, 100);
        assertEquals(1, lastSeen().size(), "the player is tracked before the pause");

        // The stubbed server answers none of the tick-time APIs, so MsptTracker falls all
        // the way back to 20 TPS -> 50ms. Anything below that is a tripped gate.
        config.preloadEnabled       = true;
        config.preloadPauseAboveMspt = 10.0;

        preloader.tick();

        assertTrue(lastSeen().isEmpty(),
                "samples kept across a pause make the next cycle measure the whole pause as one interval");
        assertTrue(requested.isEmpty(), "a paused pre-loader requests nothing: " + requested);
    }
}
