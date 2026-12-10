package dev.paperstream.viewdistancetweaks.util;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Free-heap watchdog.
 *
 * Uses the low-water mark of used heap over the last minute, not the instantaneous figure.
 * Right after a collection, used memory is the live set; the instantaneous reading counts
 * garbage and mostly says where the GC cycle happens to be.
 */
public final class MemoryMonitor {

    private MemoryMonitor() {}

    static final long WINDOW_MILLIS = 60_000L;

    /** Sampled from the tick path, so one a second is plenty and costs two native calls. */
    private static final long MIN_SAMPLE_GAP_MILLIS = 1_000L;

    private static final int MAX_SAMPLES = 512;

    /** {timestampMillis, usedBytes}, oldest first. */
    private static final Deque<long[]> SAMPLES = new ArrayDeque<>();

    // nanoTime, not currentTimeMillis: a backwards clock step would freeze the window
    // holding a stale trough and report free memory the server no longer has.
    private static long nowMillis() {
        return System.nanoTime() / 1_000_000L;
    }

    public static void sample() {
        Runtime runtime = Runtime.getRuntime();
        if (runtime.maxMemory() <= 0) return;
        record(nowMillis(), runtime.totalMemory() - runtime.freeMemory());
    }

    /** Percentage of the -Xmx ceiling that is not held by live data, 0..100. */
    public static double freePercent() {
        Runtime runtime = Runtime.getRuntime();
        long max = runtime.maxMemory();
        if (max <= 0) return 100.0; // unlimited heap (rare); never block on this

        long used = record(nowMillis(), runtime.totalMemory() - runtime.freeMemory());
        return Math.max(0.0, Math.min(100.0, ((max - used) * 100.0) / max));
    }

    /**
     * Records one sample and returns the lowest still inside the window.
     *
     * Synchronized: the engine, pre-generator and pre-loader all sample, and on Folia those
     * are different threads.
     */
    static synchronized long record(long nowMillis, long usedBytes) {
        long[] newest = SAMPLES.peekLast();
        // A timeline that jumps backwards invalidates every timestamp we hold.
        if (newest != null && nowMillis < newest[0]) {
            SAMPLES.clear();
            newest = null;
        }
        if (newest == null || nowMillis - newest[0] >= MIN_SAMPLE_GAP_MILLIS) {
            SAMPLES.addLast(new long[]{nowMillis, usedBytes});
        } else if (usedBytes < newest[1]) {
            // Collections do not wait for the sample clock, so a lower reading inside the
            // gap is kept as a correction rather than dropped.
            newest[1] = usedBytes;
        }

        long cutoff = nowMillis - WINDOW_MILLIS;
        while (!SAMPLES.isEmpty() && SAMPLES.peekFirst()[0] < cutoff) {
            SAMPLES.removeFirst();
        }
        while (SAMPLES.size() > MAX_SAMPLES) {
            SAMPLES.removeFirst();
        }

        long low = Long.MAX_VALUE;
        for (long[] sample : SAMPLES) {
            if (sample[1] < low) low = sample[1];
        }
        return low;
    }

    static synchronized void reset() {
        SAMPLES.clear();
    }

    /** Live heap in MB as the safeguard judges it. */
    public static long usedMb() {
        Runtime runtime = Runtime.getRuntime();
        return record(nowMillis(), runtime.totalMemory() - runtime.freeMemory()) / (1024 * 1024);
    }

    /** Heap in use right now, garbage included. Diagnostics only. */
    public static long usedNowMb() {
        Runtime runtime = Runtime.getRuntime();
        return (runtime.totalMemory() - runtime.freeMemory()) / (1024 * 1024);
    }

    public static long maxMb() {
        long max = Runtime.getRuntime().maxMemory();
        return max <= 0 ? -1 : max / (1024 * 1024);
    }
}
