package de.empireblocks.viewDistanceTweaks.util;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Free-heap watchdog.
 *
 * Distance increases don't only cost CPU - every extra ring of chunks stays resident in
 * the heap. A server can sit at a perfectly healthy 20ms MSPT and still be one increase
 * away from spending all its time in garbage collection, at which point MSPT reacts far
 * too late to be useful as the only signal.
 *
 * The hard part is that {@code totalMemory() - freeMemory()} counts garbage that simply
 * has not been collected yet. Every modern collector deliberately lets the heap fill
 * before reclaiming it - that is what makes it cheap - so a single reading says more about
 * where the GC cycle happens to be than about how much memory the server actually needs.
 *
 * FIX: the previous version read that instantaneous figure and added whatever the JVM was
 * still allowed to grow by ({@code max - total}). On a server started with -Xms equal to
 * -Xmx - which is what Aikar's flags and every hosting panel recommend - the heap is
 * committed in full at startup, so that second term is permanently zero and the reading
 * collapses to raw occupancy. Measured against a 2GB ZGC heap holding a 400MB live set
 * (80% genuinely free) the old formula bottomed out at 4.4% and tripped the default 15%
 * floor on 4% of samples; under G1, 5.1% and 16%. That is enough to stop growth outright,
 * because an increase needs passed-checks-for-increase CONSECUTIVE clean checks and
 * DistanceEngine resets that counter on every veto - so a minority of false readings is
 * all it takes to hold a server at its minimum distance forever.
 *
 * What is measured instead is the low-water mark of used heap over the last minute. Right
 * after any collection, used memory IS the live set, so the lowest figure seen in a recent
 * window is a real measurement of what the server actually needs - never an estimate, and
 * never higher than something the JVM genuinely reported. It needs no collector-specific
 * API: {@code MemoryPoolMXBean#getCollectionUsage} looks like the principled answer and is
 * accurate under ZGC, but G1 reports 0 for its old generation until an old-generation
 * collection has happened, which would read as "100% free" - permissive in exactly the
 * direction that risks an OOM, so it is not used.
 */
public final class MemoryMonitor {

    private MemoryMonitor() {}

    /**
     * How far back the low-water mark looks. Long enough that any server doing real work
     * has collected at least once inside it, short enough that a genuine climb in live
     * data is noticed while there is still room to react to it.
     */
    static final long WINDOW_MILLIS = 60_000L;

    /**
     * Shortest gap between two retained samples.
     *
     * {@link #sample()} is called from the engine's per-tick path so the window is filled
     * whether or not the optional features that also read this are switched on - the
     * distance check itself only runs every ticks-per-check (30s by default), which would
     * leave two samples in a window and almost never catch a collection. One reading a
     * second is 60 per window and costs two native calls.
     */
    private static final long MIN_SAMPLE_GAP_MILLIS = 1_000L;

    /** Ceiling on retained samples, in case a caller ever outruns the gap above. */
    private static final int MAX_SAMPLES = 512;

    /** {timestampMillis, usedBytes}, oldest first. */
    private static final Deque<long[]> SAMPLES = new ArrayDeque<>();

    /**
     * Records the current heap if the last reading is old enough.
     *
     * Cheap enough to call every tick: {@code totalMemory()} and {@code freeMemory()} read
     * counters the JVM already maintains and neither triggers a collection.
     */
    /**
     * Elapsed-time source for the window.
     *
     * FIX: this used to be {@code System.currentTimeMillis()}, which is a wall clock and
     * may step in either direction - an NTP correction, a VM being resumed, a host clock
     * sync. Nothing here wants to know the date; every use is a duration. A backwards step
     * larger than the sample gap was the dangerous one: {@code now - newest} goes negative,
     * so the "append a new sample" branch stops firing and only the "correct this second's
     * reading downwards" branch is left. The window then freezes with a mark that can fall
     * but never rise, and reports that stale trough as live heap for the whole length of the
     * jump - free memory the server no longer has, in the one direction that risks an OOM.
     * {@link System#nanoTime()} is monotonic within a JVM, so the condition cannot arise.
     */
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
     * Records one used-heap sample and returns the lowest one still inside the window.
     *
     * Synchronized because the callers do not share a thread: the distance engine samples
     * from its check cycle, the pre-generator and the pre-loader from their own ticks, and
     * on Folia those are different threads entirely.
     *
     * @param nowMillis  wall clock for this sample
     * @param usedBytes  heap in use right now, garbage included
     * @return the smallest usedBytes seen within WINDOW_MILLIS, this sample included
     */
    static synchronized long record(long nowMillis, long usedBytes) {
        long[] newest = SAMPLES.peekLast();
        // Belt and braces next to the monotonic clock above: a caller passing a timeline
        // that jumps backwards must not be able to freeze the window. Every retained sample
        // is timestamped on a scale that no longer holds, so the honest answer is to start
        // over - which costs one window of history and reads as the plain instantaneous
        // figure until it refills, the conservative direction.
        if (newest != null && nowMillis < newest[0]) {
            SAMPLES.clear();
            newest = null;
        }
        if (newest == null || nowMillis - newest[0] >= MIN_SAMPLE_GAP_MILLIS) {
            SAMPLES.addLast(new long[]{nowMillis, usedBytes});
        } else if (usedBytes < newest[1]) {
            // Inside the gap, but lower than what this second already recorded. A trough is
            // the whole point of the window and collections do not wait for the sample
            // clock, so the reading is kept - as a correction, not an extra entry.
            newest[1] = usedBytes;
        }

        long cutoff = nowMillis - WINDOW_MILLIS;
        while (!SAMPLES.isEmpty() && SAMPLES.peekFirst()[0] < cutoff) {
            SAMPLES.removeFirst();
        }
        // A caller sampling every tick would otherwise hold 1200 entries per minute. Dropping
        // the oldest keeps the window's recent end, which is the half that matters.
        while (SAMPLES.size() > MAX_SAMPLES) {
            SAMPLES.removeFirst();
        }

        long low = Long.MAX_VALUE;
        for (long[] sample : SAMPLES) {
            if (sample[1] < low) low = sample[1];
        }
        return low;
    }

    /** Drops the window. For tests, and for a restart that should not inherit old readings. */
    static synchronized void reset() {
        SAMPLES.clear();
    }

    /** Live heap in MB as the safeguard judges it - the window's low-water mark. */
    public static long usedMb() {
        Runtime runtime = Runtime.getRuntime();
        return record(nowMillis(), runtime.totalMemory() - runtime.freeMemory()) / (1024 * 1024);
    }

    /** Heap in use right this instant, garbage included - for diagnostics, not decisions. */
    public static long usedNowMb() {
        Runtime runtime = Runtime.getRuntime();
        return (runtime.totalMemory() - runtime.freeMemory()) / (1024 * 1024);
    }

    public static long maxMb() {
        long max = Runtime.getRuntime().maxMemory();
        return max <= 0 ? -1 : max / (1024 * 1024);
    }
}
