package de.empireblocks.viewDistanceTweaks;

import de.empireblocks.viewDistanceTweaks.config.VdtConfig;
import de.empireblocks.viewDistanceTweaks.engine.MsptTracker;
import de.empireblocks.viewDistanceTweaks.engine.VectorPreloader;
import de.empireblocks.viewDistanceTweaks.util.SchedulerAdapter;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Which chunks predictive pre-loading actually asks for.
 *
 * The feature succeeds silently - it logs only on failure - so a running server shows only
 * that terrain appears further ahead, never which chunks were requested or why. Measured on a
 * live server it does work (a bot walking into fresh terrain left generated ground 38 chunks
 * ahead with the feature on against 23 with it off), but that comparison is worth a few chunks
 * either way and says nothing about the direction logic, the budget or the duplicate
 * suppression. Those are pinned here.
 */
class VectorPreloaderRequestTest {

    /**
     * Location#isWorldLoaded() asks Bukkit whether the world is still registered, so the
     * preloader cannot be driven without a server behind it. Registered once per JVM.
     */
    /** The world the stub server should report as loaded; swapped in by each test. */
    private static volatile World currentWorld;

    /** Restores whatever was in Bukkit.server before this class ran. */
    private static Object previousServer;

    @org.junit.jupiter.api.AfterAll
    static void restoreServer() throws Exception {
        Field f = org.bukkit.Bukkit.class.getDeclaredField("server");
        f.setAccessible(true);
        f.set(null, previousServer);
    }

    private static void installServer(World world) {
        currentWorld = world;
        // Installed unconditionally rather than only when Bukkit has no server yet: another
        // test class may have left one behind, and its getWorld() answers null, which makes
        // Location#isWorldLoaded() false and the preloader return before requesting anything.
        // That made this class pass or fail depending on what ran before it.
        org.bukkit.Server server = (org.bukkit.Server) Proxy.newProxyInstance(
                org.bukkit.Server.class.getClassLoader(), new Class<?>[]{org.bukkit.Server.class},
                (p, m, args) -> switch (m.getName()) {
                    case "getWorld"  -> currentWorld;
                    case "getLogger" -> java.util.logging.Logger.getLogger("preloader-test");
                    case "getName"   -> "TestServer";
                    case "hashCode"  -> 3;
                    case "equals"    -> p == args[0];
                    case "toString"  -> "TestServer";
                    default -> throw new UnsupportedOperationException("Server." + m.getName());
                });
        // Not Bukkit.setServer(): that logs a version banner via ServerBuildInfo, which is
        // only present inside a real server jar and throws here. The field is what setServer
        // ultimately assigns.
        try {
            Field f = org.bukkit.Bukkit.class.getDeclaredField("server");
            f.setAccessible(true);
            if (previousServer == null) previousServer = f.get(null);
            f.set(null, server);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("could not install a stub server", e);
        }
    }

    /** Records every chunk the preloader asks for. */
    private static final class RecordingWorld {
        final List<int[]> requested = new ArrayList<>();
        final List<String> unanswered = new ArrayList<>();
        private World proxy;

        private static Object defaultValue(Class<?> type) {
            if (!type.isPrimitive()) return null;
            if (type == boolean.class) return false;
            if (type == int.class) return 0;
            if (type == long.class) return 0L;
            if (type == double.class) return 0.0;
            if (type == float.class) return 0.0f;
            return null;
        }

        World proxy() {
            if (proxy == null) {
                proxy = (World) Proxy.newProxyInstance(
                        World.class.getClassLoader(), new Class<?>[]{World.class},
                        (p, m, args) -> switch (m.getName()) {
                            case "getName" -> "world";
                            case "getUID"  -> WORLD_ID;
                            case "getChunkAtAsync" -> {
                                requested.add(new int[]{(int) args[0], (int) args[1]});
                                yield java.util.concurrent.CompletableFuture.completedFuture(null);
                            }
                            case "hashCode" -> 1;
                            case "equals"   -> p == args[0];
                            case "toString" -> "World[world]";
                            default -> {
                                // Deliberately not throwing UnsupportedOperationException:
                                // requestNow() catches exactly that and concludes the async
                                // chunk API is missing, which would silently disable the
                                // feature mid-test and look like "requested nothing".
                                unanswered.add(m.getName());
                                yield defaultValue(m.getReturnType());
                            }
                        });
            }
            return proxy;
        }
    }

    private static final UUID WORLD_ID = UUID.nameUUIDFromBytes("preloader-test-world".getBytes());

    private VdtConfig config;
    private VectorPreloader preloader;
    private RecordingWorld world;
    private final UUID playerId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        config = new VdtConfig();
        config.complexityWeights = new HashMap<>();
        config.preloadEnabled = true;
        config.preloadTickInterval = 10;
        config.preloadMinSpeed = 0.3;
        config.preloadLookaheadChunks = 8;
        config.preloadMaxChunksPerCycle = 64;
        config.preloadAllowGeneration = false;
        config.preloadBlendLookDirection = false;
        world = new RecordingWorld();
        installServer(world.proxy());
        preloader = new VectorPreloader(null, config, new MsptTracker(config), new SchedulerAdapter(null));
    }

    private Player playerAt(double x, double z) {
        Location loc = new Location(world.proxy(), x, 100, z);
        return (Player) Proxy.newProxyInstance(
                Player.class.getClassLoader(), new Class<?>[]{Player.class},
                (p, m, args) -> switch (m.getName()) {
                    case "getLocation"  -> loc.clone();
                    case "getUniqueId"  -> playerId;
                    case "isOnline"     -> true;
                    case "getName"      -> "Walker";
                    case "hashCode"     -> 2;
                    case "equals"       -> p == args[0];
                    case "toString"     -> "Player[Walker]";
                    default -> throw new UnsupportedOperationException(
                            "test stub has no answer for Player." + m.getName());
                });
    }

    @SuppressWarnings("unchecked")
    private void seedLastSeen(double x, double z) throws Exception {
        Field f = VectorPreloader.class.getDeclaredField("lastSeen");
        f.setAccessible(true);
        ((Map<UUID, Location>) f.get(preloader)).put(playerId, new Location(world.proxy(), x, 100, z));
    }

    private void preloadFor(Player player, int budget) throws Exception {
        Method m = VectorPreloader.class.getDeclaredMethod(
                "preloadFor", Player.class, AtomicInteger.class);
        m.setAccessible(true);
        m.invoke(preloader, player, new AtomicInteger(budget));
    }

    @Test
    @DisplayName("the first sample only seeds the position, it cannot know a direction yet")
    void firstSampleRequestsNothing() throws Exception {
        preloadFor(playerAt(0, 0), 8);
        assertTrue(world.requested.isEmpty(), "nothing to predict from a single position");
    }

    @Test
    @DisplayName("chunks are requested ahead along the movement vector")
    void requestsAheadAlongTheVector() throws Exception {
        seedLastSeen(0, 0);
        // 80 blocks east since the last sample: 8 blocks per tick over a 10-tick interval,
        // comfortably past the 0.3 threshold.
        preloadFor(playerAt(80, 0), 8);

        assertFalse(world.requested.isEmpty(),
                "a fast player heading east must trigger requests; unanswered World calls: "
                        + world.unanswered);
        int fromChunkX = 80 >> 4;
        for (int[] c : world.requested) {
            assertTrue(c[0] > fromChunkX, "requested chunk x=" + c[0] + " is not ahead of " + fromChunkX);
            assertEquals(0, c[1], "movement was purely along x, so z must not drift");
        }
        assertEquals(8, world.requested.size(), "one request per lookahead step");
    }

    @Test
    @DisplayName("heading the other way asks the other way")
    void directionFollowsMovement() throws Exception {
        seedLastSeen(0, 0);
        preloadFor(playerAt(0, -80), 8);   // north

        assertFalse(world.requested.isEmpty());
        for (int[] c : world.requested) {
            assertTrue(c[1] < 0, "requested chunk z=" + c[1] + " should be north of the player");
        }
    }

    @Test
    @DisplayName("a player who barely moved is not predicted for")
    void slowMovementIsIgnored() throws Exception {
        seedLastSeen(0, 0);
        preloadFor(playerAt(2, 0), 8);   // 0.2 blocks per tick, under the threshold
        assertTrue(world.requested.isEmpty(), "walking pace must not trigger preloading");
    }

    @Test
    @DisplayName("the budget caps the requests, however far the lookahead reaches")
    void budgetIsRespected() throws Exception {
        config.preloadLookaheadChunks = 20;
        seedLastSeen(0, 0);
        preloadFor(playerAt(200, 0), 3);
        assertEquals(3, world.requested.size(), "the shared pool is a hard cap");
    }

    @Test
    @DisplayName("a diagonal path does not spend budget on the same chunk twice")
    void diagonalPathHasNoDuplicates() throws Exception {
        seedLastSeen(0, 0);
        // 45 degrees: rounding a normalised vector repeats a chunk roughly every third step
        // unless the repeat is skipped.
        preloadFor(playerAt(80, 80), 8);

        List<String> seen = new ArrayList<>();
        for (int[] c : world.requested) {
            String key = c[0] + ":" + c[1];
            assertFalse(seen.contains(key), "chunk " + key + " was requested twice");
            seen.add(key);
        }
        assertFalse(world.requested.isEmpty());
    }

    @Test
    @DisplayName("a world change is not treated as movement")
    void crossWorldMoveIsIgnored() throws Exception {
        // The stub server only knows the main world, so this stands in for a previous
        // sample whose world is no longer loaded - the case that used to throw.
        RecordingWorld other = new RecordingWorld();
        Field f = VectorPreloader.class.getDeclaredField("lastSeen");
        f.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<UUID, Location> seen = (Map<UUID, Location>) f.get(preloader);
        seen.put(playerId, new Location(other.proxy(), 0, 100, 0));

        preloadFor(playerAt(80, 0), 8);
        assertTrue(world.requested.isEmpty(), "a teleport between worlds is not a direction");
    }
}
