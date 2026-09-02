package de.empireblocks.viewDistanceTweaks.engine;

import de.empireblocks.viewDistanceTweaks.config.VdtConfig;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Looks at what this server has actually been doing and suggests config values that fit it.
 *
 * <p>Presets guess from a category — "small server", "large network" — which is better than
 * nothing and worse than measuring. This measures: it reads the change history the engine
 * already keeps and the (chunk count, MSPT) pairs behind the prediction, and reports what
 * those say about the settings currently in force.
 *
 * <p><b>It suggests and never applies.</b> Every finding names the option, the value, and the
 * observation behind it, so an admin can disagree with the reasoning rather than having to
 * trust a number. A server that has been running for ten minutes cannot be analysed
 * meaningfully, and this says so instead of inventing something.
 */
public final class ConfigAnalyzer {

    /** How many samples before the numbers are worth drawing conclusions from. */
    private static final int MIN_SAMPLES = 10;

    /** How many recorded changes before oscillation can be told from normal movement. */
    private static final int MIN_CHANGES = 6;

    /** One thing worth telling the admin. */
    public record Finding(Severity severity, String option, String suggestion, String because) { }

    public enum Severity {
        /** Something is working against itself. */
        PROBLEM,
        /** Works, but is leaving performance or view distance on the table. */
        SUGGESTION,
        /** Nothing to change; said out loud so silence is not mistaken for no data. */
        FINE
    }

    private final VdtConfig config;

    public ConfigAnalyzer(VdtConfig config) {
        this.config = config;
    }

    /**
     * @param samples  (chunk count, MSPT) pairs, oldest first
     * @param history  recent applied changes, newest first
     * @param uptimeTicks how long the engine has been running
     */
    public List<Finding> analyse(List<double[]> samples,
                                 List<DistanceEngine.HistoryEntry> history,
                                 long uptimeTicks) {
        List<Finding> findings = new ArrayList<>();

        if (samples.size() < MIN_SAMPLES) {
            findings.add(new Finding(Severity.FINE, "-",
                    "Not enough data yet — leave it running for an hour or so.",
                    "Only " + samples.size() + " MSPT samples so far; " + MIN_SAMPLES
                            + " are needed before any of this would mean anything."));
            return findings;
        }

        double peakMspt = 0, meanMspt = 0;
        double peakChunks = 0;
        for (double[] s : samples) {
            peakChunks = Math.max(peakChunks, s[0]);
            peakMspt = Math.max(peakMspt, s[1]);
            meanMspt += s[1];
        }
        meanMspt /= samples.size();

        headroom(findings, meanMspt, peakMspt);
        thresholds(findings, meanMspt, peakMspt);
        oscillation(findings, history);
        climbRate(findings, history, uptimeTicks);
        chunkBudget(findings, peakChunks, peakMspt);

        if (findings.isEmpty()) {
            findings.add(new Finding(Severity.FINE, "-",
                    "Nothing worth changing.",
                    String.format(Locale.ROOT,
                            "Mean MSPT %.1f, peak %.1f over %d samples, and the distances are not fighting themselves.",
                            meanMspt, peakMspt, samples.size())));
        }
        return findings;
    }

    /** A server that never comes near its thresholds is being held back by something else. */
    private void headroom(List<Finding> findings, double meanMspt, double peakMspt) {
        if (peakMspt < config.increaseMsptThreshold * 0.5) {
            findings.add(new Finding(Severity.SUGGESTION, "world-settings.<world>.max-view-distance",
                    "Raise the per-world maximums — this server has room to spare.",
                    String.format(Locale.ROOT,
                            "Peak MSPT was %.1fms against an increase threshold of %.1fms. "
                                    + "It never came close to being busy, so the ceiling is what is limiting view distance, not performance.",
                            peakMspt, config.increaseMsptThreshold)));
        }
    }

    /** Thresholds too close together make the distance hunt for a value it never settles on. */
    private void thresholds(List<Finding> findings, double meanMspt, double peakMspt) {
        double gap = config.decreaseMsptThreshold - config.increaseMsptThreshold;
        if (gap < 5.0) {
            // Proportional, not a fixed subtraction: taking 7 off a decrease threshold of 6
            // suggests a negative number, which is worse than saying nothing. 15% below the
            // decrease threshold lands on 40 for the default 47, which is the shipped pair.
            double suggested = Math.max(1.0, config.decreaseMsptThreshold * 0.85);
            findings.add(new Finding(Severity.PROBLEM, "reactive-mode-settings.increase-mspt-threshold",
                    String.format(Locale.ROOT, "Widen the gap — try %.0f, keeping decrease at %.0f.",
                            suggested, config.decreaseMsptThreshold),
                    String.format(Locale.ROOT,
                            "Only %.1fms separates the two thresholds. That is the dead zone the distance "
                                    + "is meant to settle in; too narrow and it steps up and down forever.", gap)));
        }
        if (meanMspt > config.decreaseMsptThreshold) {
            findings.add(new Finding(Severity.PROBLEM, "-",
                    "This server is over its decrease threshold on average, not just at peaks.",
                    String.format(Locale.ROOT,
                            "Mean MSPT %.1fms is above the %.1fms threshold. The plugin will hold distances "
                                    + "at the minimum and cannot fix the underlying load — look for the cause first.",
                            meanMspt, config.decreaseMsptThreshold)));
        }
    }

    /** Up, down, up, down on one world is the signature of settings fighting each other. */
    private void oscillation(List<Finding> findings, List<DistanceEngine.HistoryEntry> history) {
        if (history.size() < MIN_CHANGES) return;

        int flips = 0;
        Boolean previousWasUp = null;
        for (DistanceEngine.HistoryEntry e : history) {
            boolean up = e.newView() > e.oldView() || e.newSim() > e.oldSim();
            if (previousWasUp != null && previousWasUp != up) flips++;
            previousWasUp = up;
        }

        if (flips >= history.size() / 2) {
            findings.add(new Finding(Severity.PROBLEM, "reactive-mode-settings.revert-increase-if-overloaded",
                    "Turn this on, and widen the threshold gap.",
                    String.format(Locale.ROOT,
                            "%d of the last %d changes reversed direction. The distance is hunting rather than settling.",
                            flips, history.size())));
        }
    }

    /** Recovering too slowly is the most common complaint, and it is measurable. */
    private void climbRate(List<Finding> findings, List<DistanceEngine.HistoryEntry> history, long uptimeTicks) {
        double secondsPerStep = (config.ticksPerCheck / 20.0) * config.passedChecksForIncrease;
        double secondsPerChunk = secondsPerStep / Math.max(config.maxIncreaseStep, 1);

        if (secondsPerChunk > 120.0) {
            findings.add(new Finding(Severity.SUGGESTION, "passed-checks-for-increase",
                    String.format(Locale.ROOT, "Lower to %d, or raise max-increase-step to 2.",
                            Math.max(config.passedChecksForIncrease / 2, 2)),
                    String.format(Locale.ROOT,
                            "At %d checks of %.0fs and %d chunk(s) a step, growing one chunk takes %.1f minutes. "
                                    + "Climbing from minimum to maximum would take most of an hour of uninterrupted good health.",
                            config.passedChecksForIncrease, config.ticksPerCheck / 20.0,
                            config.maxIncreaseStep, secondsPerChunk / 60.0)));
        }

        if (config.maxDecreaseStep < config.maxIncreaseStep) {
            findings.add(new Finding(Severity.PROBLEM, "reactive-mode-settings.max-decrease-step",
                    "Raise it to at least max-increase-step.",
                    String.format(Locale.ROOT,
                            "Distance grows %d at a time but shrinks only %d. Under load it cannot give back "
                                    + "what it took as fast as it took it.",
                            config.maxIncreaseStep, config.maxDecreaseStep)));
        }
    }

    /** In mixed mode the budget can be the real ceiling while MSPT looks fine. */
    private void chunkBudget(List<Finding> findings, double peakChunks, double peakMspt) {
        if (!config.adjustmentMode.equals("mixed") && !config.adjustmentMode.equals("proactive")) return;

        int target = config.globalTickingChunkTarget + config.globalNonTickingChunkTarget;
        if (target <= 0) return;

        double used = peakChunks / target;
        if (used > 0.95 && peakMspt < config.increaseMsptThreshold) {
            findings.add(new Finding(Severity.SUGGESTION, "proactive-mode-settings.global-ticking-chunk-count-target",
                    String.format(Locale.ROOT, "Raise the targets — try %d ticking.",
                            (int) (config.globalTickingChunkTarget * 1.3)),
                    String.format(Locale.ROOT,
                            "Chunk count reached %.0f%% of the budget while peak MSPT stayed at %.1fms, below the "
                                    + "%.1fms increase threshold. The budget is the ceiling here, not performance.",
                            used * 100, peakMspt, config.increaseMsptThreshold)));
        } else if (used < 0.4 && peakMspt > config.decreaseMsptThreshold) {
            findings.add(new Finding(Severity.SUGGESTION, "proactive-mode-settings.global-ticking-chunk-count-target",
                    String.format(Locale.ROOT, "Lower the targets — try %d ticking.",
                            (int) (config.globalTickingChunkTarget * 0.7)),
                    String.format(Locale.ROOT,
                            "MSPT peaked at %.1fms while only %.0f%% of the chunk budget was in use. The budget is "
                                    + "set higher than this hardware can carry, so MSPT has to do the braking alone.",
                            peakMspt, used * 100)));
        }
    }
}
