package de.empireblocks.viewDistanceTweaks;

import de.empireblocks.viewDistanceTweaks.config.VdtConfig;
import de.empireblocks.viewDistanceTweaks.engine.ChunkGenTracker;
import de.empireblocks.viewDistanceTweaks.engine.MsptTracker;
import de.empireblocks.viewDistanceTweaks.engine.PreGenerator;
import de.empireblocks.viewDistanceTweaks.util.SchedulerAdapter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.Collection;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Where a run may safely be resumed from. */
class PreGenResumePointTest {

    private PreGenerator generator() {
        VdtConfig config = new VdtConfig();
        return new PreGenerator(null, config, new MsptTracker(config), new ChunkGenTracker(config),
                new SchedulerAdapter(null));
    }

    private void set(PreGenerator pregen, String field, int value) throws Exception {
        Field f = PreGenerator.class.getDeclaredField(field);
        f.setAccessible(true);
        f.setInt(pregen, value);
    }

    @SuppressWarnings("unchecked")
    private Collection<Integer> unresolved(PreGenerator pregen) throws Exception {
        Field f = PreGenerator.class.getDeclaredField("unresolved");
        f.setAccessible(true);
        return (Collection<Integer>) f.get(pregen);
    }

    @Test
    @DisplayName("progress stops at the lowest unfinished chunk, not at the frontier minus a count")
    void progressFollowsTheLowestOutstandingPosition() throws Exception {
        PreGenerator pregen = generator();
        set(pregen, "radius", 30);          // 3721 chunks, well past the positions used here
        set(pregen, "index", 100);          // the probe frontier

        // One chunk left behind early on, everything after it already answered.
        unresolved(pregen).add(5);

        assertEquals(5, pregen.processedCount(),
                "counting outstanding work would have said 99 and skipped chunk 5 on resume");
    }

    @Test
    @DisplayName("several unfinished chunks still resume from the earliest of them")
    void earliestOutstandingWins() throws Exception {
        PreGenerator pregen = generator();
        set(pregen, "radius", 30);
        set(pregen, "index", 500);
        unresolved(pregen).add(410);
        unresolved(pregen).add(12);
        unresolved(pregen).add(377);

        assertEquals(12, pregen.processedCount());
    }

    @Test
    @DisplayName("with nothing outstanding, progress is the frontier itself")
    void nothingOutstandingMeansFullProgress() throws Exception {
        PreGenerator pregen = generator();
        set(pregen, "radius", 30);
        set(pregen, "index", 250);

        assertEquals(250, pregen.processedCount());
    }
}
