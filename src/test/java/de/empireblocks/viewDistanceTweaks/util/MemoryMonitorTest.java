package de.empireblocks.viewDistanceTweaks.util;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The low-water window behind the memory safeguard.
 *
 * The bug this replaces was reported from a server started with -Xms equal to -Xmx under
 * ZGC, where the safeguard blocked every increase forever. The reading is driven by where
 * the GC cycle happens to be, not by how much memory the server needs, and a committed
 * heap removes the one term that used to paper over that. The numbers below are the shape
 * of a real allocation sawtooth: used climbs as garbage piles up, drops back to the live
 * set on collection, climbs again.
 */
class MemoryMonitorTest {

    private static final long MB = 1024L * 1024L;

    @BeforeEach
    void clearWindow() {
        MemoryMonitor.reset();
    }

    @Test
    @DisplayName("the lowest reading inside the window wins, so garbage between collections is ignored")
    void lowWaterMarkSurvivesTheSawtooth() {
        long t = 1_000_000L;
        // A 400MB live set with garbage climbing on top of it, collected at the end.
        assertEquals(400 * MB, MemoryMonitor.record(t,            400 * MB));
        assertEquals(400 * MB, MemoryMonitor.record(t + 5_000,    900 * MB));
        assertEquals(400 * MB, MemoryMonitor.record(t + 10_000,  1500 * MB));
        assertEquals(400 * MB, MemoryMonitor.record(t + 15_000,  1900 * MB));
        // Collection lands; the trough confirms what was live all along.
        assertEquals(400 * MB, MemoryMonitor.record(t + 20_000,   410 * MB));
    }

    @Test
    @DisplayName("a reading taken at the top of the sawtooth no longer decides anything on its own")
    void peakReadingDoesNotBlockOnItsOwn() {
        long t = 1_000_000L;
        MemoryMonitor.record(t, 400 * MB);              // post-collection trough
        long low = MemoryMonitor.record(t + 25_000, 1900 * MB); // sampled at the peak

        long max = 2048 * MB;
        double freeFromWindow = (max - low) * 100.0 / max;
        double freeFromPeak   = (max - 1900 * MB) * 100.0 / max;

        assertTrue(freeFromWindow > 75.0,
                "the window sees the live set: " + freeFromWindow + "%");
        assertTrue(freeFromPeak < 15.0,
                "the bare instantaneous reading is what used to trip the 15% floor: " + freeFromPeak + "%");
    }

    @Test
    @DisplayName("a trough older than the window stops counting, so a real climb is still noticed")
    void staleTroughExpires() {
        long t = 1_000_000L;
        MemoryMonitor.record(t, 400 * MB);
        // Same heap a full window later, and it never came back down: live data really grew.
        long low = MemoryMonitor.record(t + MemoryMonitor.WINDOW_MILLIS + 1, 1800 * MB);
        assertEquals(1800 * MB, low, "the old trough must not keep vouching for a heap that has moved on");
    }

    @Test
    @DisplayName("a heap that genuinely fills still reports low, so the safeguard keeps working")
    void agenuinelyFullHeapStillBlocks() {
        long t = 1_000_000L;
        // Every collection leaves the heap nearly as full as it found it - this is the case
        // the safeguard exists for, and it has to survive the fix.
        MemoryMonitor.record(t,          1850 * MB);
        MemoryMonitor.record(t + 5_000,  1990 * MB);
        long low = MemoryMonitor.record(t + 10_000, 1880 * MB);

        long max = 2048 * MB;
        double free = (max - low) * 100.0 / max;
        assertTrue(free < 15.0, "still below the default floor: " + free + "%");
    }

    @Test
    @DisplayName("the live figure is never above what the JVM actually reported")
    void neverOptimisticBeyondAMeasurement() {
        long t = 1_000_000L;
        MemoryMonitor.record(t,         700 * MB);
        MemoryMonitor.record(t + 1_000, 900 * MB);
        long low = MemoryMonitor.record(t + 2_000, 1300 * MB);
        assertEquals(700 * MB, low, "the low-water mark is a reading, not an extrapolation");
    }

    @Test
    @DisplayName("against a live JVM the figure stays inside 0..100 and beats raw occupancy")
    void liveJvmReadingIsSane() {
        double free = MemoryMonitor.freePercent();
        assertTrue(free >= 0.0 && free <= 100.0, "out of range: " + free);

        Runtime runtime = Runtime.getRuntime();
        long max = runtime.maxMemory();
        if (max > 0) {
            double instantaneous = (max - (runtime.totalMemory() - runtime.freeMemory())) * 100.0 / max;
            assertTrue(free >= instantaneous - 0.5,
                    "the window can only ever report more free than the instant reading, got "
                            + free + " vs " + instantaneous);
        }
        assertTrue(MemoryMonitor.maxMb() != 0);
        assertTrue(MemoryMonitor.usedNowMb() >= 0);
    }

    @Test
    @DisplayName("a timeline that steps backwards restarts the window instead of freezing it")
    void backwardsClockDoesNotFreezeTheWindow() {
        long t = 1_000_000L;
        MemoryMonitor.record(t, 400 * MB);

        // The clock steps back an hour: an NTP correction, a resumed VM, a host clock sync.
        // Read from System.currentTimeMillis() this was reachable, and it was the dangerous
        // direction - "now minus newest" goes negative, so the branch that appends a sample
        // never fires again and only the one that corrects the current second DOWNWARDS is
        // left. The 400MB trough then kept vouching for a heap that had filled up, for the
        // whole length of the jump, and the safeguard reported free memory that was gone.
        long low = MemoryMonitor.record(t - 3_600_000L, 1900 * MB);

        assertEquals(1900 * MB, low, "a stale trough must not outlive the timeline it was taken on");
    }

    @Test
    @DisplayName("the window keeps working normally once the timeline settles again")
    void windowRefillsAfterAClockStep() {
        long t = 1_000_000L;
        MemoryMonitor.record(t, 1900 * MB);
        MemoryMonitor.record(t - 3_600_000L, 1900 * MB);   // the step

        // From here the clock behaves, and a genuine collection has to be believed again.
        long shifted = t - 3_600_000L;
        assertEquals(1900 * MB, MemoryMonitor.record(shifted + 1_000, 1950 * MB));
        assertEquals(420 * MB, MemoryMonitor.record(shifted + 2_000, 420 * MB),
                "the window has to track the live set again after the step");
    }
}
