package de.empireblocks.viewDistanceTweaks;

import de.empireblocks.viewDistanceTweaks.config.VdtConfig;
import de.empireblocks.viewDistanceTweaks.engine.ChunkGenTracker;
import org.bukkit.Chunk;
import org.bukkit.World;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Whether pre-generation's own chunks stay out of the chunk-generation safeguard.
 *
 * They have to: the safeguard exists to notice players outrunning the generator, and if it
 * counts pre-gen as well then starting a run clamps everyone's view distance — the plugin
 * fighting its own feature.
 *
 * A newly generated chunk reaches the tracker TWICE, through ChunkPopulateEvent and through
 * ChunkLoadEvent with isNewChunk(). Both funnel into count(), which is what these tests
 * drive, because the interaction between the pre-gen claim and the duplicate suppression is
 * the whole point.
 */
class ChunkGenClaimTest {

    private VdtConfig config;
    private ChunkGenTracker tracker;
    private Method count;

    private World world;

    @BeforeEach
    void setUp() throws Exception {
        config = new VdtConfig();
        config.chunkGenSafeguardEnabled = true;
        config.chunkGenPerSecondThreshold = 15;
        tracker = new ChunkGenTracker(config);
        count = ChunkGenTracker.class.getDeclaredMethod("count", Chunk.class);
        count.setAccessible(true);
        world = (World) Proxy.newProxyInstance(World.class.getClassLoader(), new Class<?>[]{World.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getName"  -> "world";
                    case "hashCode" -> "world".hashCode();
                    case "equals"   -> p == a[0];
                    case "toString" -> "World[world]";
                    default -> throw new UnsupportedOperationException("World." + m.getName());
                });
    }

    private Chunk chunk(int x, int z) {
        return (Chunk) Proxy.newProxyInstance(Chunk.class.getClassLoader(), new Class<?>[]{Chunk.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getWorld" -> world;
                    case "getX"     -> x;
                    case "getZ"     -> z;
                    case "hashCode" -> x * 31 + z;
                    case "equals"   -> p == a[0];
                    case "toString" -> "Chunk[" + x + "," + z + "]";
                    default -> throw new UnsupportedOperationException("Chunk." + m.getName());
                });
    }

    /** Both events for one freshly generated chunk. */
    private void bothEventsFor(int x, int z) throws Exception {
        count.invoke(tracker, chunk(x, z));  // ChunkPopulateEvent
        count.invoke(tracker, chunk(x, z));  // ChunkLoadEvent, isNewChunk() == true
    }

    /** Publishes the running window as the per-second rate. */
    private void closeWindow() {
        for (int i = 0; i < 20; i++) tracker.tick();
    }

    @Test
    @DisplayName("a claimed pre-gen chunk is not counted, even though it arrives twice")
    void preGenChunksDoNotFeedTheSafeguard() throws Exception {
        for (int i = 0; i < 40; i++) {
            tracker.claimForPreGen("world", i, 0);
            bothEventsFor(i, 0);
        }
        closeWindow();

        assertEquals(0, tracker.getRate("world"),
                "pre-gen's own terrain must not register as player-driven generation");
        assertTrue(!tracker.isGenerating("world"),
                "the safeguard must not trip on a pre-generation run");
    }

    @Test
    @DisplayName("genuine generation still counts once, not twice")
    void playerDrivenGenerationStillCountsOnce() throws Exception {
        for (int i = 0; i < 10; i++) bothEventsFor(i, 5);
        closeWindow();

        assertEquals(10, tracker.getRate("world"),
                "each chunk reaches the tracker twice and must be counted exactly once");
    }
}
