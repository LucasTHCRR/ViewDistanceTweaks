package de.empireblocks.viewDistanceTweaks.engine;

import de.empireblocks.viewDistanceTweaks.config.VdtConfig;
import de.empireblocks.worldmspttracker.api.TrackerOptions;
import de.empireblocks.worldmspttracker.api.WorldMsptSample;
import de.empireblocks.worldmspttracker.api.WorldMsptTracker;
import org.bukkit.World;
import org.bukkit.plugin.Plugin;

import java.util.List;

/**
 * Per-world MSPT attribution, on top of the WorldMSPT Tracker library.
 *
 * <h2>Why this is not just "use the per-world number"</h2>
 *
 * Every threshold in this plugin — decrease-mspt-threshold at 47ms, increase at 40ms — is
 * calibrated against the <em>whole server's</em> tick time. The library reports a world's
 * <em>share</em> of that tick, which on a three-world server is a number around 15ms even
 * when the server is on fire. Feeding that straight into calcReactiveDist() would mean the
 * decrease threshold is never reached again and the plugin quietly stops defending the
 * server. Correct-looking code, silently broken behaviour.
 *
 * So the share is used to <em>redistribute</em> the global figure rather than to replace it:
 *
 * <pre>
 *   fairShare   = 1 / (number of worlds with players)
 *   attribution = worldShare / fairShare        clamped to [minFactor, maxFactor]
 *   effective   = globalMspt * attribution
 * </pre>
 *
 * A world carrying exactly its fair share sees the global figure, unchanged. A world
 * carrying twice its share sees twice the figure and gets throttled first; a quiet world
 * sees less and is left alone, or is allowed to grow while its noisy neighbour shrinks.
 *
 * Two consequences worth stating because they are the point of the design:
 * <ul>
 *   <li>On a single-world server every factor is 1.0, so behaviour is <em>identical</em> to
 *       not having this feature at all. Same for a server whose worlds are evenly loaded.</li>
 *   <li>The thresholds an admin already tuned keep meaning what they meant. Nothing has to
 *       be re-calibrated when this is switched on.</li>
 * </ul>
 *
 * <h2>Degradation</h2>
 *
 * Everything here is optional at runtime. If the library is missing from the jar, if the
 * server is still filling its first measurement window, or if a world has not been observed,
 * the attribution factor is 1.0 — which is exactly the old behaviour. No call site needs a
 * null check or a feature test.
 */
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
     * the only caller is the attribution test — the arithmetic below is the part worth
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
     * Starts measuring, unless disabled. Safe to call again after {@link #shutdown()} —
     * /vdt reload goes through exactly that path when the feature is toggled at runtime.
     */
    public void start() {
        shutdown();
        unavailableReason = null;

        if (!config.perWorldMsptEnabled) return;

        try {
            // obtain() rather than create(): if another plugin on this server already runs
            // the library, we read from its measurement instead of starting a second one.
            // The options below are therefore a preference, not a guarantee — they apply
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
            // Shutting down is best-effort — a library that fails here must not stop the
            // plugin from disabling cleanly.
        }
        tracker = null;
    }

    // -------------------------------------------------------------------------
    // State
    // -------------------------------------------------------------------------

    /**
     * Whether per-world figures are actually available right now.
     *
     * <p>Guarded like every other call into the library: a handle that was shut down from the
     * other side throws rather than answering, and this sits on the path of every distance
     * check. "Cannot tell" has to read as "not available", never as an exception escaping into
     * the tick.
     */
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
     * The MSPT figure {@code world} should be judged by, on the same scale as the configured
     * thresholds. Returns {@code globalMspt} unchanged whenever attribution is unavailable
     * or would be meaningless.
     *
     * @param activeWorlds how many worlds are competing for the tick — worlds with players.
     *                     Passed in rather than counted here so the caller's notion of
     *                     "active" stays the single source of truth.
     */
    public double effectiveMspt(World world, double globalMspt, int activeWorlds) {
        return globalMspt * attributionFactor(world, activeWorlds);
    }

    /**
     * How much of the tick this world carries relative to an even split. 1.0 means "exactly
     * its fair share", and is what every caller gets when the feature is off.
     */
    public double attributionFactor(World world, int activeWorlds) {
        // Only guards the division. This deliberately does NOT bail out at activeWorlds == 1:
        // a single-world server needs no special case, because that world's share is 1.0 and
        // 1.0 / (1/1) is already 1.0. Bailing out early instead made every OTHER world on such
        // a server — the empty nether, the untouched end — get factor 1.0 too, so they were
        // judged by the full server-wide figure and throttled alongside the world actually
        // causing the load. Observed on a live server: world_the_end at 0% of the tick, no
        // players in it, walked down step for step with the overworld.
        if (!isActive() || activeWorlds <= 0) return 1.0;

        WorldMsptSample sample = sampleOf(world);
        if (sample == null) return 1.0;

        // An exact source reports measured milliseconds on its own scale, not a slice of the
        // server tick, so redistributing the server-wide figure by its shares is meaningless.
        // On Folia the figure is a region's tick PERIOD, and every region that is keeping up
        // reports the tick rate — so three worlds come out at 33/33/34% whether one of them
        // is carrying everything or all three are idle. Measured on a live Folia server: with
        // all eight players in the overworld, every world including the two empty ones was
        // scaled by the same 0.50, the overworld included. Scaling by a number that carries no
        // information is worse than not scaling, so the plain figure stands.
        //
        // This does mean per-world attribution has no effect on Folia while its regions keep
        // up, which is the honest outcome: below the tick rate the exact source genuinely
        // cannot tell a busy region from an idle one. Use preferExactSource(false) to get the
        // load proxy, and with it attribution, on Folia too.
        if (sample.exact()) return 1.0;

        double share = sample.shareOfTotal();
        // A share of exactly 0 is a measurement, not a gap: it says this world costs nothing
        // this cycle. Treating it as "unknown" and falling back to 1.0 is what made idle
        // worlds get judged by the whole server's figure. Only a nonsensical reading falls
        // back — a missing one already returned above, where the sample is null.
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
