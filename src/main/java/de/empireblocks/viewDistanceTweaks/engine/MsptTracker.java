package de.empireblocks.viewDistanceTweaks.engine;

import de.empireblocks.viewDistanceTweaks.config.VdtConfig;
import org.bukkit.Bukkit;

import java.util.ArrayDeque;
import java.util.Deque;

// reads MSPT/TPS/tick-time variance from Paper's API
public final class MsptTracker {

    private final VdtConfig config;

    // Own rolling window of per-tick MSPT samples, one appended per real server tick
    // via sampleTick(). This is what makes reactive-mode-settings.mspt-tracker-settings.
    // collection-period actually mean something: Paper's own getTickTimes() ring buffer
    // caps out at ~100 samples (~5s at 20 TPS), so relying on it alone silently ignores
    // any collection-period configured longer than that.
    private final Deque<Double> collectionWindow = new ArrayDeque<>();

    public MsptTracker(VdtConfig config) {
        this.config = config;
    }

    /** Called once per server tick to feed the collection-period rolling window. */
    public void sampleTick() {
        try {
            long[] tickTimes = Bukkit.getServer().getTickTimes();
            if (tickTimes == null || tickTimes.length == 0) return;

            // FIX: this took tickTimes[length - 1] as "the tick that just finished". The
            // API promises no such thing - its whole contract is "a sample of the servers
            // last tick times", with nothing said about order. A ring buffer written
            // modulo its length, which is the ordinary way to keep the last N of anything,
            // puts the newest entry at a position that moves every tick; the last index
            // would then hold the same reading for a hundred ticks at a stretch and this
            // window would record it a hundred times over.
            //
            // The mean of the whole sample needs no such assumption and is right either
            // way. It costs the per-tick resolution the old line appeared to have but
            // never reliably had, and over a collection-period spanning many samples the
            // long-run average is the same.
            double mean = 0.0;
            for (long t : tickTimes) mean += t / 1_000_000.0;
            mean /= tickTimes.length;

            // synchronized: bStats reads this same deque from its own timer thread via
            // getAverageMspt(), while this runs on the main thread every tick
            synchronized (collectionWindow) {
                collectionWindow.addLast(mean);
                while (collectionWindow.size() > Math.max(config.msptCollectionPeriod, 1)) {
                    collectionWindow.pollFirst();
                }
            }
        } catch (Throwable ignored) {
            // getTickTimes() not available on this server jar - collection window just
            // stays empty and getAverageMspt() falls back to the legacy API below.
        }
    }

    // FIX: a previous implementation measured time between successive runs of a
    // runTaskTimer(period=1) task using System.nanoTime(). That does NOT reflect real
    // server tick duration - Bukkit's scheduler executes repeating tasks on its own
    // ~50ms tick-slot cadence, so the measured delta converges on ~50ms regardless of
    // how fast the actual world/tick logic runs. Paper exposes real recent tick
    // durations directly - use that instead.
    public double getAverageMspt() {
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
            // getTickTimes() not available on this server jar - variance tracking degrades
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
        try {
            double[] tps = Bukkit.getServer().getTPS();
            return tps.length > 0 ? Math.min(tps[0], 20.0) : 20.0;
        } catch (Exception e) {
            return 20.0;
        }
    }
}
