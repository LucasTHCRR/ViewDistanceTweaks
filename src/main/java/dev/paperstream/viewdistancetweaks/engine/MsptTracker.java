package dev.paperstream.viewdistancetweaks.engine;

import dev.paperstream.viewdistancetweaks.config.VdtConfig;
import org.bukkit.Bukkit;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

// Reads MSPT/TPS/tick-time variance from Paper's API
public final class MsptTracker {

    private final VdtConfig config;

    // Own rolling window of per-tick MSPT samples, one appended per real server tick
    // via sampleTick(). This is what makes reactive-mode-settings.mspt-tracker-settings.
    // collection-period actually mean something: Paper's own getTickTimes() ring buffer
    // caps out at ~100 samples (~5s at 20 TPS), so relying on it alone silently ignores
    // any collection-period configured longer than that.
    private final Deque<Double> collectionWindow = new ArrayDeque<>();

    // Folia hat keinen gemeinsamen Tick: gemessen wird in der Region jedes Spielers, die langsamste zählt.
    private static final long REGION_READING_MAX_AGE_NANOS = 15_000_000_000L;
    private final Map<UUID, RegionReading> regionReadings = new ConcurrentHashMap<>();

    private record RegionReading(double mspt, double tps, long takenAt) {}

    public MsptTracker(VdtConfig config) {
        this.config = config;
    }

    /** Nur Folia: muss auf dem Region-Thread des Spielers laufen. */
    public void recordPlayerRegion(UUID player) {
        try {
            double mspt = Bukkit.getServer().getAverageTickTime();
            double[] tps = Bukkit.getServer().getTPS();
            regionReadings.put(player, new RegionReading(mspt,
                    tps.length > 0 ? Math.min(tps[0], 20.0) : 20.0, System.nanoTime()));
        } catch (Throwable ignored) {
        }
    }

    public void forgetPlayerRegion(UUID player) {
        regionReadings.remove(player);
    }

    public int freshRegionReadings() {
        int count = 0;
        long now = System.nanoTime();
        for (RegionReading r : regionReadings.values()) {
            if (now - r.takenAt() <= REGION_READING_MAX_AGE_NANOS) count++;
        }
        return count;
    }

    public java.util.List<Double> freshRegionMspt() {
        long now = System.nanoTime();
        return regionReadings.values().stream()
                .filter(r -> now - r.takenAt() <= REGION_READING_MAX_AGE_NANOS)
                .map(RegionReading::mspt)
                .sorted(java.util.Comparator.reverseOrder())
                .toList();
    }

    private Double worstRegionMspt() {
        List<Double> fresh = freshRegionMspt();
        return fresh.isEmpty() ? null : fresh.get(0);
    }

    // Untere Mitte: eine einzelne langsame Region zieht die Welt nicht mit
    private Double medianRegionMspt() {
        List<Double> fresh = freshRegionMspt();
        return fresh.isEmpty() ? null : fresh.get(fresh.size() / 2);
    }

    /** MSPT der Region, in der dieser Spieler zuletzt gemessen wurde, oder null. */
    public Double regionMsptOf(UUID player) {
        RegionReading r = regionReadings.get(player);
        if (r == null || System.nanoTime() - r.takenAt() > REGION_READING_MAX_AGE_NANOS) return null;
        return r.mspt();
    }

    /** Called once per server tick to feed the collection-period rolling window. */
    public void sampleTick() {
        try {
            long[] tickTimes = Bukkit.getServer().getTickTimes();
            if (tickTimes == null || tickTimes.length == 0) return;

            // This took tickTimes[length - 1] as "the tick that just finished".
            double mean = 0.0;
            for (long t : tickTimes) mean += t / 1_000_000.0;
            mean /= tickTimes.length;

            // Synchronized: bStats reads this same deque from its own timer thread via
            // getAverageMspt(), while this runs on the main thread every tick
            synchronized (collectionWindow) {
                collectionWindow.addLast(mean);
                while (collectionWindow.size() > Math.max(config.msptCollectionPeriod, 1)) {
                    collectionWindow.pollFirst();
                }
            }
        } catch (Throwable ignored) {
            // GetTickTimes() not available on this server jar - collection window just
            // stays empty and getAverageMspt() falls back to the legacy API below.
        }
    }

    // A previous implementation measured time between successive runs of a
    // runTaskTimer(period=1) task using System.nanoTime(). That does NOT reflect real
    // server tick duration - Bukkit's scheduler executes repeating tasks on its own
    // ~50ms tick-slot cadence, so the measured delta converges on ~50ms regardless of
    // how fast the actual world/tick logic runs. Paper exposes real recent tick
    // durations directly - use that instead.
    public double getAverageMspt() {
        Double region = config.regionThrottleEnabled ? medianRegionMspt() : worstRegionMspt();
        if (region != null) return region;
        synchronized (collectionWindow) {
            if (!collectionWindow.isEmpty()) {
                double sum = 0;
                for (double v : collectionWindow) sum += v;
                return sum / collectionWindow.size();
            }
        }
        try {
            // Paper API (1.20+): recent tick durations in nanoseconds. Only reached before
            // sampleTick() has collected anything yet (e.g. right after enable).
            long[] tickTimes = Bukkit.getServer().getTickTimes();
            if (tickTimes != null && tickTimes.length > 0) {
                double sum = 0;
                for (long t : tickTimes) sum += t / 1_000_000.0;
                return sum / tickTimes.length;
            }
        } catch (Throwable ignored) {
            // Fall through to legacy API below if getTickTimes() isn't available on this server jar
        }
        try {
            // Older Paper/Spigot fallback: single rolling average tick time in ms
            return Bukkit.getServer().getAverageTickTime();
        } catch (Throwable ignored) {
            // Last resort: derive a rough estimate from TPS (imprecise, but never wrong-by-design like the old method)
            double tps = getTps();
            return tps > 0 ? 1000.0 / tps : 50.0;
        }
    }

    // A sample of recent tick times, capped at msptVarianceSampleWindow; empty if this
    // server jar doesn't support it. Deliberately not described as ordered: the API makes
    // no promise about that, and standard deviation does not care which order a sample
    // arrives in. Only the mean and the spread are read from this.
    public double[] getRecentTickTimesMs() {
        try {
            long[] tickTimes = Bukkit.getServer().getTickTimes();
            if (tickTimes == null || tickTimes.length == 0) return new double[0];
            int window = Math.min(config.msptVarianceSampleWindow, tickTimes.length);
            double[] out = new double[window];
            int startIdx = tickTimes.length - window;
            for (int i = 0; i < window; i++) {
                out[i] = tickTimes[startIdx + i] / 1_000_000.0;
            }
            return out;
        } catch (Throwable ignored) {
            // GetTickTimes() not available on this server jar - variance tracking degrades
            // gracefully to "no data" (hasEnoughVarianceSamples() will return false).
            return new double[0];
        }
    }

    public boolean hasEnoughVarianceSamples() {
        return getRecentTickTimesMs().length >= config.msptVarianceMinSamples;
    }

    // Standard deviation of recent per-tick MSPT samples. A high average can hide a
    // perfectly smooth server that's just generally loaded, while a low average can
    // hide a server that's smooth 90% of the time and spikes hard the other 10%
    // (e.g. every redstone clock pulse, every scheduled task burst). Players feel
    // the spikes, not the average - this gives that its own signal.
    public double getMsptStdDev() {
        double[] samples = getRecentTickTimesMs();
        if (samples.length < 2) return 0.0;
        double mean = 0;
        for (double s : samples) mean += s;
        mean /= samples.length;
        double sqDiffSum = 0;
        for (double s : samples) sqDiffSum += (s - mean) * (s - mean);
        return Math.sqrt(sqDiffSum / samples.length);
    }

    public double getTps() {
        double lowest = Double.MAX_VALUE;
        long now = System.nanoTime();
        for (RegionReading r : regionReadings.values()) {
            if (now - r.takenAt() <= REGION_READING_MAX_AGE_NANOS) lowest = Math.min(lowest, r.tps());
        }
        if (lowest != Double.MAX_VALUE) return lowest;
        try {
            double[] tps = Bukkit.getServer().getTPS();
            return tps.length > 0 ? Math.min(tps[0], 20.0) : 20.0;
        } catch (Exception e) {
            return 20.0;
        }
    }
}
