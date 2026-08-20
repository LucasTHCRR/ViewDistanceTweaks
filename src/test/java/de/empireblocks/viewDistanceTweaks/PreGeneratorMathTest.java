package de.empireblocks.viewDistanceTweaks;

import de.empireblocks.viewDistanceTweaks.config.VdtConfig;
import de.empireblocks.viewDistanceTweaks.engine.ChunkGenTracker;
import de.empireblocks.viewDistanceTweaks.engine.MsptTracker;
import de.empireblocks.viewDistanceTweaks.engine.PreGenerator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The pre-generator's own arithmetic, which decides how much work a radius actually means.
 *
 * A radius is typed in chunks but squares into the workload, and the gap between "1000" and
 * four million chunks is exactly the kind of thing that is easy to get wrong and expensive
 * to discover later.
 */
class PreGeneratorMathTest {

    /** plugin is null on purpose: the constructor stores it without dereferencing. */
    private PreGenerator generator() {
        VdtConfig config = new VdtConfig();
        return new PreGenerator(null, config, new MsptTracker(config), new ChunkGenTracker(config));
    }

    private void setRadius(PreGenerator pregen, int radius) throws Exception {
        Field field = PreGenerator.class.getDeclaredField("radius");
        field.setAccessible(true);
        field.setInt(pregen, radius);
    }

    @Test
    @DisplayName("total chunks is the full square around the centre, not a disc")
    void totalChunksSquaresTheRadius() throws Exception {
        PreGenerator pregen = generator();

        setRadius(pregen, 0);
        assertEquals(1, pregen.totalChunks(), "radius 0 is the centre chunk alone");

        setRadius(pregen, 1);
        assertEquals(9, pregen.totalChunks(), "radius 1 is a 3x3 block");

        setRadius(pregen, 250);
        assertEquals(251_001, pregen.totalChunks(), "the documented default");

        // The figure that prompted the size warning in the first place.
        setRadius(pregen, 1000);
        assertEquals(4_004_001, pregen.totalChunks());
        assertTrue(pregen.totalChunks() > 250_000, "a run this size must trip the warning");
    }

    @Test
    @DisplayName("progress never exceeds 100% and the ETA stays honest before any samples")
    void progressAndEtaAreBounded() throws Exception {
        PreGenerator pregen = generator();
        setRadius(pregen, 10);

        assertEquals(0, pregen.processedCount());
        assertEquals(0.0, pregen.percentComplete());
        // Without completed chunks there is no rate, and an invented ETA would be worse
        // than admitting there is none.
        assertEquals(0.0, pregen.chunksPerSecond());
        assertEquals(-1, pregen.etaSeconds());

        Field index = PreGenerator.class.getDeclaredField("index");
        index.setAccessible(true);
        index.setInt(pregen, 10_000); // far past the end
        assertEquals(pregen.totalChunks(), pregen.processedCount(), "processed is clamped to the total");
        assertEquals(100.0, pregen.percentComplete());
    }
}
