package de.empireblocks.viewDistanceTweaks.engine;

import de.empireblocks.viewDistanceTweaks.config.VdtConfig;
import de.empireblocks.worldmspttracker.api.TrackerOptions;
import de.empireblocks.worldmspttracker.api.WorldMsptSample;
import de.empireblocks.worldmspttracker.api.WorldMsptTracker;
import org.bukkit.World;
import org.bukkit.plugin.Plugin;

import java.util.List;

/** Per-world MSPT attribution, on top of the WorldMSPT Tracker library. */
public final class PerWorldMsptTracker {

    private final Plugin plugin;
    private final VdtConfig config;

    /** Null when disabled by config, or when the library could not be started. */
    private WorldMsptTracker tracker;

    /** Set once if starting failed, so the warning is logged one time rather than per tick. */
    private String unavailableReason;

    public PerWorldMsptTracker(Plugin plugin, VdtConfig config) {
        this.plugin = plugin;
        this.config = config;
    }

    /**
     * Attaches an already-running tracker instead of starting one. Package-private because
     * the only caller is the attribution test - the arithmetic below is the part worth
     * testing and it needs no server, but {@link #start()} does.
     */
    PerWorldMsptTracker(Plugin plugin, VdtConfig config, WorldMsptTracker tracker) {
        this.plugin = plugin;
        this.config = config;
        this.tracker = tracker;
    }

    // -------------------------------------------------------------------------
    // Lifecycle
    // -------------------------------------------------------------------------

    /**
     * Starts measuring, unless disabled. Safe to call again after {@link #shutdown()} -
     * /vdt reload goes through exactly that path when the feature is toggled at runtime.
     */
    public void start() {
        shutdown();
        unavailableReason = null;

        if (!config.perWorldMsptEnabled) return;

        try {
            // Obtain() rather than create(): if another plugin on this server already runs
            // the library, we read from its measurement instead of starting a second one.
            // The options below are therefore a preference, not a guarantee - they apply
            // only if this plugin ends up being the host.
            tracker = WorldMsptTracker.obtain(plugin, TrackerOptions.builder()
                    .costSampleInterval(config.perWorldMsptSampleInterval)
                    .preferExactSource(config.perWorldMsptPreferExact)
                    .build());

            if (config.logChanges) {
                plugin.getLogger().info(String.format(
                        "Per-world MSPT active (%s, hosting: %s).",
                        tracker.describeSource(), tracker.isHost()));
            }
        } catch (Throwable t) {
            // A missing or mis-shaded library must not stop the plugin from loading. Every
            // reader below falls back to the global figure, which is what the plugin did
            // before this feature existed.
            tracker = null;
            unavailableReason = t.getMessage() == null ? t.toString() : t.getMessage();
            plugin.getLogger().warning(
                    "Per-world MSPT unavailable, falling back to server-wide MSPT: " + unavailableReason);
        }
    }

    public void shutdown() {
        if (tracker == null) return;
        try {
            tracker.shutdown();
        } catch (Throwable ignored) {
            // Shutting down is best-effort - a library that fails here must not stop the
            // plugin from disabling cleanly.
        }
        tracker = null;
    }

    // -------------------------------------------------------------------------
    // State
    // -------------------------------------------------------------------------

    /** Guarded: a handle shut down from the other side throws, and this runs every check. */
    public boolean isActive() {
        if (tracker == null) return false;
        try {
            return tracker.hasData();
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Human-readable state for /vdt mspt and /vdt status. */
    public String describe() {
        if (!config.perWorldMsptEnabled) return "disabled";
        if (tracker == null) {
            return unavailableReason == null ? "not started" : "unavailable (" + unavailableReason + ")";
        }
        if (!tracker.hasData()) return tracker.describeSource() + " (warming up)";
        return tracker.describeSource() + (tracker.isHost() ? " (hosting)" : " (shared)");
    }

    // -------------------------------------------------------------------------
    // Attribution
    // -------------------------------------------------------------------------

    /**
     * The MSPT {@code world} should be judged by, on the scale of the configured thresholds.
     *
     * @param activeWorlds worlds with players, passed in so the caller's count stays the
     *                     single source of truth.
     */
    public double effectiveMspt(World world, double globalMspt, int activeWorlds) {
        return globalMspt * attributionFactor(world, activeWorlds);
    }

    /**
     * How much of the tick this world carries relative to an even split. 1.0 means "exactly
     * its fair share", and is what every caller gets when the feature is off.
     */
    public double attributionFactor(World world, int activeWorlds) {
        // Guards the division only. No early return at activeWorlds == 1 on purpose: that
        // world's share is already 1.0, and bailing out gave the empty worlds 1.0 as well.
        if (!isActive() || activeWorlds <= 0) return 1.0;

        WorldMsptSample sample = sampleOf(world);
        if (sample == null) return 1.0;

        // An exact source measures its own scale, not a slice of the server tick, so
        // rescaling by its shares carries no information. On Folia that means attribution
        // does nothing while regions keep up; preferExactSource(false) falls back to the
        // load proxy.
        if (sample.exact()) return 1.0;

        double share = sample.shareOfTotal();
        // A share of exactly 0 is a measurement, not a gap: it says this world costs nothing
        // this cycle. Treating it as "unknown" and falling back to 1.0 is what made idle
        // worlds get judged by the whole server's figure. Only a nonsensical reading falls
        // back - a missing one already returned above, where the sample is null.
        if (!Double.isFinite(share) || share < 0.0) return 1.0;

        double fairShare = 1.0 / activeWorlds;
        double factor = share / fairShare;
        if (!Double.isFinite(factor)) return 1.0;

        // Clamped on both ends. Without an upper bound a world briefly holding nearly the
        // whole tick would multiply an already-high global figure into a target far below
        // its minimum, and the plugin would slam it to the floor over a transient. Without a
        // lower bound a quiet world on a genuinely overloaded server would be told the
        // server is fine and keep growing, which is the opposite of what an admin wants
        // while the server is struggling.
        return Math.max(config.perWorldMsptMinFactor, Math.min(config.perWorldMsptMaxFactor, factor));
    }

    /** This world's own contribution in ms, or the global figure when unavailable. */
    public double rawMspt(World world, double globalMspt) {
        WorldMsptSample sample = sampleOf(world);
        return sample == null ? globalMspt : sample.mspt();
    }

    /** Fraction of the server tick this world accounts for, 0..1. Negative when unknown. */
    public double shareOf(World world) {
        WorldMsptSample sample = sampleOf(world);
        return sample == null ? -1.0 : sample.shareOfTotal();
    }

    /** Worst-first list of everything observed, or empty when unavailable. */
    public List<WorldMsptSample> samples() {
        if (!isActive()) return List.of();
        try {
            return tracker.sampleAll();
        } catch (Throwable ignored) {
            return List.of();
        }
    }

    /** The single world carrying the most of the tick, or null. Used for log lines. */
    public WorldMsptSample worstWorld() {
        List<WorldMsptSample> all = samples();
        return all.isEmpty() ? null : all.get(0);
    }

    private WorldMsptSample sampleOf(World world) {
        if (!isActive() || world == null) return null;
        try {
            return tracker.sample(world);
        } catch (Throwable ignored) {
            // A library fault must never take down a distance check.
            return null;
        }
    }
}
