package de.empireblocks.viewDistanceTweaks.util;

/**
 * Free-heap watchdog.
 *
 * Distance increases don't only cost CPU — every extra ring of chunks stays resident in
 * the heap. A server can sit at a perfectly healthy 20ms MSPT and still be one increase
 * away from spending all its time in garbage collection, at which point MSPT reacts far
 * too late to be useful as the only signal.
 *
 * The subtlety is that {@code Runtime#freeMemory()} is free space inside the *currently
 * allocated* heap, not what the JVM could still grow to. Comparing it against totalMemory()
 * therefore reports "nearly full" on any healthy server that simply hasn't grown its heap
 * yet. What matters is free space relative to maxMemory() — the -Xmx ceiling.
 */
public final class MemoryMonitor {

    private MemoryMonitor() {}

    /** Percentage of the -Xmx ceiling that is still available, 0..100. */
    public static double freePercent() {
        Runtime runtime = Runtime.getRuntime();
        long max   = runtime.maxMemory();       // -Xmx
        long total = runtime.totalMemory();     // currently allocated
        long free  = runtime.freeMemory();      // unused inside `total`

        if (max <= 0) return 100.0; // unlimited heap (rare); never block on this

        // Everything the JVM could still hand out: unused space in the current heap,
        // plus everything it is still allowed to grow by.
        long available = free + (max - total);
        return Math.max(0.0, Math.min(100.0, (available * 100.0) / max));
    }

    public static long usedMb() {
        Runtime runtime = Runtime.getRuntime();
        return (runtime.totalMemory() - runtime.freeMemory()) / (1024 * 1024);
    }

    public static long maxMb() {
        long max = Runtime.getRuntime().maxMemory();
        return max <= 0 ? -1 : max / (1024 * 1024);
    }
}
