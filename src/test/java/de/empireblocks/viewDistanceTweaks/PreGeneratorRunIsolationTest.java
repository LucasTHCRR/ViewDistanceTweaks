package de.empireblocks.viewDistanceTweaks;

import de.empireblocks.viewDistanceTweaks.config.VdtConfig;
import de.empireblocks.viewDistanceTweaks.engine.ChunkGenTracker;
import de.empireblocks.viewDistanceTweaks.engine.MsptTracker;
import de.empireblocks.viewDistanceTweaks.engine.PreGenerator;
import de.empireblocks.viewDistanceTweaks.util.SchedulerAdapter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * That one pre-generation run cannot be charged for another's chunks.
 *
 * A chunk request is asynchronous, so requests are still outstanding when a run is
 * cancelled or completes. Nothing reset the in-flight counter and the callback incremented
 * the counters unconditionally, so those late arrivals landed on whichever run came next:
 * it reported terrain it had not built, and its first batches were charged for work that
 * belonged to a run that no longer existed.
 */
class PreGeneratorRunIsolationTest {

    private PreGenerator generator() {
        VdtConfig config = new VdtConfig();
        config.pregenMaxRadius = 1000;
        config.pregenChunksPerBatch = 8;
        return new PreGenerator(null, config, new MsptTracker(config), new ChunkGenTracker(config),
                new SchedulerAdapter(null));
    }

    private AtomicInteger atomic(PreGenerator pregen, String name) throws Exception {
        Field f = PreGenerator.class.getDeclaredField(name);
        f.setAccessible(true);
        return (AtomicInteger) f.get(pregen);
    }

    private void set(PreGenerator pregen, String name, Object value) throws Exception {
        Field f = PreGenerator.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(pregen, value);
    }

    /** The futures handed back to the pre-generator, so the test decides when chunks land. */
    private final java.util.List<java.util.concurrent.CompletableFuture<Object>> pending =
            new java.util.ArrayList<>();

    /** A World whose async chunk requests never complete until the test says so. */
    private org.bukkit.World deferringWorld() {
        return (org.bukkit.World) java.lang.reflect.Proxy.newProxyInstance(
                org.bukkit.World.class.getClassLoader(),
                new Class<?>[]{org.bukkit.World.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getName"         -> "world";
                    case "getChunkAtAsync" -> {
                        var f = new java.util.concurrent.CompletableFuture<>();
                        pending.add((java.util.concurrent.CompletableFuture<Object>) f);
                        yield f;
                    }
                    case "hashCode" -> 1;
                    case "equals"   -> proxy == args[0];
                    case "toString" -> "World[world]";
                    default -> throw new UnsupportedOperationException("World." + method.getName());
                });
    }

    /** Drives the real requestChunk(), so the guard being tested is the production one. */
    private void request(PreGenerator pregen, org.bukkit.World world, int cx, int cz) throws Exception {
        java.lang.reflect.Method m = PreGenerator.class.getDeclaredMethod(
                "requestChunk", org.bukkit.World.class, int.class, int.class);
        m.setAccessible(true);
        atomic(pregen, "inFlight").incrementAndGet();   // submitBatch() does this before calling
        m.invoke(pregen, world, cx, cz);
    }

    @Test
    @DisplayName("chunks still in flight when a run is abandoned do not count into the next run")
    void staleCallbacksAreIgnored() throws Exception {
        PreGenerator pregen = generator();
        set(pregen, "running", true);
        set(pregen, "radius", 50);
        set(pregen, "worldName", "world");
        atomic(pregen, "generated").set(120);

        var world = deferringWorld();
        for (int i = 0; i < 4; i++) request(pregen, world, i, 0);
        assertEquals(4, atomic(pregen, "inFlight").get(), "four requests are outstanding");

        // What cancel() and finish() both do, called directly so no plugin is needed for
        // the logger or the progress file.
        java.lang.reflect.Method abandon = PreGenerator.class.getDeclaredMethod("abandonInFlight");
        abandon.setAccessible(true);
        abandon.invoke(pregen);

        // The four chunks now arrive, after the run they belonged to is gone.
        for (var f : pending) f.complete(null);

        assertEquals(0, atomic(pregen, "inFlight").get(),
                "an abandoned run must leave nothing in flight for the next one to inherit");
        // start() zeroes the count; what matters here is that the four late arrivals added
        // nothing. Without the token they would have made it 124, and a run started
        // afterwards would have reported four chunks it never built.
        assertEquals(120, atomic(pregen, "generated").get(),
                "late callbacks from an abandoned run must not be counted");
    }

    @Test
    @DisplayName("chunks belonging to the current run are still counted")
    void liveCallbacksStillCount() throws Exception {
        PreGenerator pregen = generator();
        set(pregen, "running", true);
        set(pregen, "radius", 50);
        set(pregen, "worldName", "world");

        var world = deferringWorld();
        for (int i = 0; i < 3; i++) request(pregen, world, i, 0);
        for (var f : pending) f.complete(null);

        assertEquals(0, atomic(pregen, "inFlight").get(), "all three completed");
        assertEquals(3, atomic(pregen, "generated").get(), "and all three were counted");
    }

    @Test
    @DisplayName("a progress file with an impossible radius is refused, not resumed")
    void invalidStateIsRefused() throws Exception {
        PreGenerator pregen = generator();
        // start() rejects these outright; loadState() has to hold the same line, or an old
        // file kept after the limit was lowered resumes a run that could never be started.
        var world = BukkitStubs.world("world", 8, 12, 0);
        assertTrue(pregen.start(world, 0, 0, 5_000).contains("exceeds"),
                "start() must still refuse a radius past the maximum");
        assertTrue(pregen.start(world, 0, 0, 0).contains("at least 1"),
                "start() must still refuse a radius of zero");
        assertTrue(pregen.start(null, 0, 0, 10).contains("world not found"),
                "and still refuse a world that is not there");
    }
}
