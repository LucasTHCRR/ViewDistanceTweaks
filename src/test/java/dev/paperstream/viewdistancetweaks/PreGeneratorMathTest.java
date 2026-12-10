package dev.paperstream.viewdistancetweaks;

import dev.paperstream.viewdistancetweaks.config.VdtConfig;
import dev.paperstream.viewdistancetweaks.engine.ChunkGenTracker;
import dev.paperstream.viewdistancetweaks.engine.MsptTracker;
import dev.paperstream.viewdistancetweaks.engine.PreGenerator;
import dev.paperstream.viewdistancetweaks.util.SchedulerAdapter;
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
        return new PreGenerator(null, config, new MsptTracker(config), new ChunkGenTracker(config),
                new SchedulerAdapter(null));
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

    // ---------------------------------------------------------------------
    // Rate and ETA
    // ---------------------------------------------------------------------

    /** Feeds the rolling window directly: {timestampMs, processed, generated}. */
    @SuppressWarnings("unchecked")
    private void sample(PreGenerator pregen, long t, int processed, int generated) throws Exception {
        Field f = PreGenerator.class.getDeclaredField("rateSamples");
        f.setAccessible(true);
        ((java.util.Deque<long[]>) f.get(pregen)).addLast(new long[]{t, processed, generated});
    }

    @Test
    @DisplayName("crossing existing terrain does not produce a two-minute ETA for an hours-long run")
    void skippingDoesNotShrinkTheEta() throws Exception {
        PreGenerator pregen = generator();
        setRadius(pregen, 200);                       // 160801 chunks, the reported run

        // Ten seconds of what a resumed run actually looks like: ~1000 chunks/s processed,
        // nearly all of them already on disk, a trickle genuinely generated.
        for (int s = 0; s <= 10; s++) {
            sample(pregen, 1_000L * s, 16_000 + s * 1000, s * 11);
        }

        assertTrue(pregen.chunksPerSecond() > 900, "the blended rate should still show the skip speed");
        assertTrue(pregen.generationRate() > 9 && pregen.generationRate() < 13,
                "generation rate should reflect the 11/s actually being built, was " + pregen.generationRate());
        assertTrue(pregen.skipRate() > 900, "skip rate should carry the rest");

        // Blended: 160801-26000 remaining at ~1000/s would read as roughly two minutes.
        long eta = pregen.etaSeconds();
        assertTrue(eta > 3 * 3600,
                "ETA must follow the generation rate, not the skip rate - got " + eta + "s");
    }

    @Test
    @DisplayName("while nothing is being generated the ETA says so instead of guessing")
    void pureSkippingReportsUnknownEta() throws Exception {
        PreGenerator pregen = generator();
        setRadius(pregen, 200);
        for (int s = 0; s <= 5; s++) sample(pregen, 1_000L * s, 1000 * s, 0);

        assertEquals(0.0, pregen.generationRate(), "nothing generated yet");
        assertEquals(-1, pregen.etaSeconds(), "an unknown ETA must be reported as unknown");
        assertTrue(pregen.skipRate() > 900, "the skip rate is still worth showing");
    }
}
