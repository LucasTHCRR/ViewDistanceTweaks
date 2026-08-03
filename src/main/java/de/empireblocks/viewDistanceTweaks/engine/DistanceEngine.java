package de.empireblocks.viewDistanceTweaks.engine;

import de.empireblocks.viewDistanceTweaks.config.VdtConfig;
import de.empireblocks.viewDistanceTweaks.config.WorldSettings;
import static de.empireblocks.viewDistanceTweaks.util.TextUtil.colorize;
import static de.empireblocks.viewDistanceTweaks.util.TextUtil.parseInt;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.permissions.PermissionAttachmentInfo;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;

/**
 * Core decision-making and world-mutation logic: works out the target sim/view
 * distance per world (proactive / reactive / mixed) and applies it, subject to
 * confirmation delays, step caps, MSPT prediction and variance overload.
 *
 * {@link #computePlan} is a pure, side-effect-free preview of what the tick dispatcher
 * would do next for a world — the two share every calculation so they can never drift apart.
 *
 * Scheduling: instead of a single global BukkitTask timer, {@link #tick()} runs every
 * server tick and dispatches per-world checks according to each world's own effective
 * interval (its own {@code ticks-per-check} override, or the global default). Shared
 * aggregates that aren't meaningful per-world (average MSPT, variance, the proactive
 * chunk-budget weight sum, MSPT-prediction history) are refreshed on the global
 * interval only, in {@link #refreshGlobalSnapshot()}, and cached for whichever world's
 * timer fires next.
 */
public final class DistanceEngine {

    private final JavaPlugin plugin;
    private final VdtConfig config;
    private final MsptTracker msptTracker;

    private final Map<String, Integer> increaseCounters = new HashMap<>();
    private final Map<String, Integer> decreaseCounters = new HashMap<>();
    // FIX/FEATURE: revert-increase-if-overloaded — tracks worlds where an increase
    // was just applied, along with the sim/view distance from before that increase,
    // so a sudden overload on the very next check can be rolled back immediately
    // instead of waiting through the normal passed-checks-for-decrease delay.
    private final Map<String, int[]>  pendingIncreaseRevert = new HashMap<>();
    private final Map<String, long[]> temporaryOverrides    = new HashMap<>();

    // Per-world ticks-since-last-check, used by the tick dispatcher to honor each
    // world's own effective check interval.
    private final Map<String, Integer> worldCheckCounters = new HashMap<>();

    // Recent (chunkCount, mspt) samples used by the MSPT-prediction linear regression
    // in wouldPredictionBlock(); refreshed on the global interval in refreshGlobalSnapshot().
    private final LinkedList<double[]> msptChunkHistory = new LinkedList<>();

    private long    tickCounter         = 0;
    private boolean startupGraceActive  = false;
    private long    startupGraceEndTick = 0;

    // Tick the start-delay is measured from — reset by armSchedule() so /vdt enable and
    // /vdt reload each honor start-delay again, same as recreating the old BukkitTask did.
    private long enableTick = 0;

    // Ticks since the last refreshGlobalSnapshot() call.
    private long globalCycleCounter = 0;

    // Cached shared aggregates, refreshed on the global interval and reused by whichever
    // world's own interval fires in between refreshes.
    private double  cachedMspt            = 50.0;
    private double  cachedMsptStdDev      = 0.0;
    private boolean cachedVarianceOverload = false;
    private double  cachedWeightSum       = 0.0001;

    // bStats: how often revert-increase-if-overloaded has fired since the last bStats
    // submission. Reset every time it's read — see getAndResetRevertEventCount().
    private int revertEventCount = 0;

    public DistanceEngine(JavaPlugin plugin, VdtConfig config, MsptTracker msptTracker) {
        this.plugin = plugin;
        this.config = config;
        this.msptTracker = msptTracker;
    }

    // -------------------------------------------------------------------------
    // Tick dispatcher
    // -------------------------------------------------------------------------

    /** (Re)arms the check schedule: start-delay counts from now, per-world phase resets. */
    public void armSchedule() {
        enableTick = tickCounter;
        globalCycleCounter = 0;
        worldCheckCounters.clear();
    }

    /** Called once per server tick. Advances the clock, expires overrides, dispatches checks. */
    public void tick() {
        tickCounter++;
        msptTracker.sampleTick();
        if (!temporaryOverrides.isEmpty()) {
            temporaryOverrides.entrySet().removeIf(e -> tickCounter >= e.getValue()[2]);
        }

        if (!config.pluginEnabled) return;
        if (tickCounter - enableTick < config.startDelay) return;

        // FEATURE: startup-grace — hold at the fixed grace distances until the
        // configured duration has passed, then let normal proactive/reactive logic resume.
        if (startupGraceActive) {
            if (tickCounter < startupGraceEndTick) return;
            startupGraceActive = false;
            plugin.getLogger().info("Startup grace period ended, resuming normal adjustment.");
        }

        globalCycleCounter++;
        if (globalCycleCounter >= config.ticksPerCheck) {
            globalCycleCounter = 0;
            refreshGlobalSnapshot();
        }

        for (World world : Bukkit.getWorlds()) {
            WorldSettings ws = config.getSettings(world.getName());
            int interval = ws.effectiveTicksPerCheck(config);
            int elapsed = worldCheckCounters.merge(world.getName(), 1, Integer::sum);
            if (elapsed >= interval) {
                worldCheckCounters.put(world.getName(), 0);
                checkWorld(world, ws);
            }
        }

        // FEATURE: per-player-fixed-view-distance — runs on the same cadence as the
        // global snapshot refresh, so it also catches players who join or get/lose the
        // permission mid-session without needing its own dedicated timer.
        if (config.perPlayerFixedViewEnabled && globalCycleCounter == 0) {
            applyPerPlayerFixedView();
        }
    }

    public long getTickCounter() {
        return tickCounter;
    }

    /**
     * Ticks remaining until this world's next check (accounting for a still-pending
     * start-delay). Returns -1 if the plugin is disabled, so callers can distinguish
     * "not scheduled" from "0 ticks left".
     */
    public long getTicksUntilNextCheck(String worldName) {
        if (!config.pluginEnabled) return -1;
        long delayRemaining = (enableTick + config.startDelay) - tickCounter;
        if (delayRemaining > 0) return delayRemaining;

        WorldSettings ws = config.getSettings(worldName);
        int interval = ws.effectiveTicksPerCheck(config);
        int elapsed = worldCheckCounters.getOrDefault(worldName, 0);
        return Math.max(interval - elapsed, 0);
    }

    /** bStats: events since the last read. Resets on read — see {@link #tick()} callers. */
    public int getAndResetRevertEventCount() {
        int c = revertEventCount;
        revertEventCount = 0;
        return c;
    }

    public boolean isStartupGraceActive() {
        return startupGraceActive;
    }

    public long getStartupGraceEndTick() {
        return startupGraceEndTick;
    }

    // FEATURE: startup-grace — force a low sim/view distance immediately on enable,
    // so the server never jumps straight to max (and potentially crashes/overloads)
    // before the normal proactive/reactive logic has had a chance to observe real load.
    // The grace period ends startupGraceDurationTicks after plugin enable; tick()
    // then takes back over as usual (clampStep already limits how fast it can climb).
    public void applyStartupGrace() {
        startupGraceActive  = true;
        startupGraceEndTick = config.startupGraceDurationTicks; // compared against tickCounter, which starts at 0
        for (World world : Bukkit.getWorlds()) {
            WorldSettings ws = config.getSettings(world.getName());
            int sim  = ws.excludeSimulation ? world.getSimulationDistance() : Math.min(config.startupGraceSim,  ws.maxSimDistance);
            int view = ws.excludeView       ? world.getViewDistance()       : Math.max(sim, Math.min(config.startupGraceView, ws.maxViewDistance));
            applyDistances(world, sim, view, true);
        }
        plugin.getLogger().info("Startup grace active: sim=" + config.startupGraceSim + ", view=" + config.startupGraceView
                + " for " + config.startupGraceDurationTicks + " ticks.");
    }

    // -------------------------------------------------------------------------
    // Temporary overrides (/vdt simulationdistance|viewdistance)
    // -------------------------------------------------------------------------

    public void setTemporaryOverride(String worldName, int simDist, int viewDist, long expiryTick) {
        temporaryOverrides.put(worldName, new long[]{simDist, viewDist, expiryTick});
    }

    public void clearTemporaryOverride(String worldName) {
        temporaryOverrides.remove(worldName);
    }

    // -------------------------------------------------------------------------
    // Plan preview (/vdt simulate)
    // -------------------------------------------------------------------------

    /**
     * Pure calculation of what the plugin would do on the next check, for every
     * world (or a single world if worldFilter != null). Does NOT touch any
     * world's actual sim/view distance, does NOT mutate increase/decrease
     * counters or pendingIncreaseRevert/temporaryOverrides state. Safe to call
     * at any time, as often as wanted (e.g. from /vdt simulate).
     *
     * NOTE: because this doesn't mutate the confirmation counters, "wouldApplyNow"
     * reflects "if the confirmation delay were already satisfied this check" for
     * increases/decreases that haven't cleared passed-checks-for-increase/decrease
     * yet — the reason string clarifies this so admins aren't confused why a
     * simulated change doesn't show up live a moment later.
     */
    public List<PlanEntry> computePlan(String worldFilter) {
        List<PlanEntry> plan = new ArrayList<>();
        if (!config.pluginEnabled) return plan;

        double currentMspt = msptTracker.getAverageMspt();
        double msptStdDev  = msptTracker.getMsptStdDev();
        boolean varianceOverload = config.msptVarianceEnabled
                && msptTracker.hasEnoughVarianceSamples()
                && msptStdDev > config.msptVarianceThreshold
                && currentMspt >= config.msptVarianceMinAvgMspt;

        double totalWeight = 0.0;
        for (World world : Bukkit.getWorlds()) {
            WorldSettings ws = config.getSettings(world.getName());
            if (!world.getPlayers().isEmpty()) {
                totalWeight += ws.chunkWeight * (ws.priorityWorld ? 1.5 : 1.0);
            }
        }
        final double weightSum = Math.max(totalWeight, 0.0001);

        for (World world : Bukkit.getWorlds()) {
            if (worldFilter != null && !world.getName().equalsIgnoreCase(worldFilter)) continue;

            WorldSettings ws = config.getSettings(world.getName());
            int currentSim  = world.getSimulationDistance();
            int currentView = world.getViewDistance();

            if (temporaryOverrides.containsKey(world.getName())) {
                long[] ov = temporaryOverrides.get(world.getName());
                plan.add(new PlanEntry(world.getName(), currentSim, currentView, (int) ov[0], (int) ov[1],
                        true, "Active temporary override (/vdt simulationdistance|viewdistance)"));
                continue;
            }

            // Same target-calculation pipeline the tick dispatcher uses (see checkWorld()) —
            // computeTarget() is shared so this preview can never drift from the real thing.
            int[] target = computeTarget(world, ws, currentSim, currentView, currentMspt, varianceOverload, weightSum);
            int targetSim  = target[0];
            int targetView = target[1];

            StringBuilder reason = new StringBuilder();
            switch (config.adjustmentMode) {
                case "proactive" -> reason.append("proactive: chunk-budget target");
                case "reactive"  -> reason.append(String.format("reactive: mspt=%.1f", currentMspt));
                case "mixed"     -> {
                    if (currentMspt > config.decreaseMsptThreshold) {
                        reason.append(String.format("mixed: overloaded (mspt=%.1f > %.1f), taking lower of proactive/reactive",
                                currentMspt, config.decreaseMsptThreshold));
                    } else {
                        reason.append(String.format("mixed: mspt=%.1f, taking higher of proactive/reactive", currentMspt));
                    }
                }
                default -> reason.append("unknown adjustment-mode");
            }
            if (varianceOverload) {
                reason.append(String.format(" | high MSPT variance (stddev=%.1fms > %.1fms): forcing decrease",
                        msptStdDev, config.msptVarianceThreshold));
            }

            boolean simIncreasing  = targetSim  > currentSim;
            boolean viewIncreasing = targetView > currentView;
            boolean anyIncrease    = simIncreasing || viewIncreasing;
            boolean anyDecrease    = targetSim < currentSim || targetView < currentView;

            boolean blockedByVarianceIncrease = varianceOverload && config.msptVarianceBlockIncrease && anyIncrease && !anyDecrease;
            boolean blockedByPrediction = false;
            if (!anyDecrease && anyIncrease && config.msptPredictionEnabled) {
                blockedByPrediction = wouldPredictionBlock(targetSim);
            }

            boolean wouldApplyNow;
            if (blockedByVarianceIncrease) {
                wouldApplyNow = false;
                reason.append(" | increase blocked by high MSPT variance");
                targetSim = currentSim;
                targetView = currentView;
            } else if (anyDecrease) {
                int curDecreaseCount = decreaseCounters.getOrDefault(world.getName(), 0) + 1;
                wouldApplyNow = curDecreaseCount >= config.passedChecksForDecrease;
                reason.append(String.format(" | decrease confirm %d/%d", curDecreaseCount, config.passedChecksForDecrease));
            } else if (anyIncrease) {
                if (blockedByPrediction) {
                    wouldApplyNow = false;
                    reason.append(" | increase blocked by MSPT prediction");
                    targetSim = currentSim;
                    targetView = currentView;
                } else {
                    int curIncreaseCount = increaseCounters.getOrDefault(world.getName(), 0) + 1;
                    wouldApplyNow = curIncreaseCount >= config.passedChecksForIncrease;
                    reason.append(String.format(" | increase confirm %d/%d", curIncreaseCount, config.passedChecksForIncrease));
                }
            } else {
                wouldApplyNow = false;
                reason.append(" | no change needed");
            }

            plan.add(new PlanEntry(world.getName(), currentSim, currentView, targetSim, targetView,
                    wouldApplyNow, reason.toString()));
        }

        return plan;
    }

    // -------------------------------------------------------------------------
    // Global snapshot (shared aggregates, refreshed on the global interval)
    // -------------------------------------------------------------------------

    // Refreshes MSPT/variance/weightSum/prediction-history — everything that isn't
    // meaningful for a single world in isolation — on the global ticks-per-check
    // cadence. checkWorld() reuses whatever this last computed, however many (or few)
    // worlds fire their own check in between two refreshes.
    private void refreshGlobalSnapshot() {
        cachedMspt = msptTracker.getAverageMspt();
        cachedMsptStdDev = msptTracker.getMsptStdDev();
        // FEATURE: mspt-variance — a server can look fine on average but still be
        // stuttering tick-to-tick. When enabled and stddev of recent tick times
        // exceeds variance-threshold, treat the server as overloaded for decrease
        // purposes (and optionally block increases), even if the plain average is
        // still under decrease-mspt-threshold.
        cachedVarianceOverload = config.msptVarianceEnabled
                && msptTracker.hasEnoughVarianceSamples()
                && cachedMsptStdDev > config.msptVarianceThreshold
                && cachedMspt >= config.msptVarianceMinAvgMspt;
        if (cachedVarianceOverload && config.logChanges) {
            plugin.getLogger().info(String.format("MSPT variance high (stddev=%.2fms > %.2fms threshold) — treating as overloaded.",
                    cachedMsptStdDev, config.msptVarianceThreshold));
        }

        int totalTicking    = 0;
        int totalNonTicking = 0;
        // FIX: sum of chunk-weight across worlds that actually have players, needed so
        // calcProactiveSimDist/ViewDist can give each world its correct weighted share
        // of the global budget (previously chunkWeight was only used to shrink the
        // *counted* totals, never to affect each world's own target).
        double totalWeight = 0.0;
        for (World world : Bukkit.getWorlds()) {
            WorldSettings ws = config.getSettings(world.getName());
            int[] counts = countChunks(world, ws);
            totalTicking    += (int) (counts[0] * ws.chunkWeight);
            totalNonTicking += (int) (counts[1] * ws.chunkWeight);
            if (!world.getPlayers().isEmpty()) {
                totalWeight += ws.chunkWeight * (ws.priorityWorld ? 1.5 : 1.0);
            }
        }
        cachedWeightSum = Math.max(totalWeight, 0.0001); // avoid division by zero

        // Prediction sample
        if (config.msptPredictionEnabled) {
            msptChunkHistory.addLast(new double[]{totalTicking + totalNonTicking, cachedMspt});
            // FIX: ticksPerCheck is now guaranteed to be >= 20
            int maxSamples = config.msptPredictionHistoryLength * 60 / (config.ticksPerCheck / 20);
            while (msptChunkHistory.size() > Math.max(maxSamples, 1)) msptChunkHistory.pollFirst();
        }
    }

    // -------------------------------------------------------------------------
    // Shared target calculation
    // -------------------------------------------------------------------------

    // Everything checkWorld() and computePlan() have in common: mode selection,
    // variance-forced decrease, step clamping, prioritize-simulation-distance,
    // min/max bounds, never-reduce-below-players and the view>=sim invariant. Returns
    // {targetSim, targetView} — NOT yet gated by the confirmation-counter/apply
    // decision, which differs between "preview" and "apply" callers by design.
    private int[] computeTarget(World world, WorldSettings ws, int currentSim, int currentView,
                                 double currentMspt, boolean varianceOverload, double weightSum) {
        int targetSim, targetView;

        switch (config.adjustmentMode) {
            case "proactive" -> {
                targetSim  = calcProactiveSimDist(world, ws, weightSum);
                targetView = calcProactiveViewDist(world, ws, weightSum, targetSim);
            }
            case "reactive" -> {
                targetSim  = calcReactiveDist(currentSim,  ws.minSimDistance,  ws.maxSimDistance,  currentMspt);
                targetView = calcReactiveDist(currentView, ws.minViewDistance, ws.maxViewDistance, currentMspt);
            }
            case "mixed" -> {
                int proSim    = calcProactiveSimDist(world, ws, weightSum);
                int proView   = calcProactiveViewDist(world, ws, weightSum, proSim);
                int reactSim  = calcReactiveDist(currentSim,  ws.minSimDistance,  ws.maxSimDistance,  currentMspt);
                int reactView = calcReactiveDist(currentView, ws.minViewDistance, ws.maxViewDistance, currentMspt);

                if (currentMspt > config.decreaseMsptThreshold) {
                    // Overloaded: take the LOWER value (prioritize decreasing)
                    targetSim  = Math.min(proSim,  reactSim);
                    targetView = Math.min(proView, reactView);
                } else {
                    // Not overloaded: take the HIGHER value (allow increasing)
                    targetSim  = Math.max(proSim,  reactSim);
                    targetView = Math.max(proView, reactView);
                }
            }
            default -> {
                // Unreachable in practice — VdtConfig.validate() clamps adjustment-mode to
                // "mixed" for any unrecognized value before this ever runs. Kept as a safety
                // net so an invalid mode never silently applies a target.
                plugin.getLogger().warning("Unknown adjustment-mode: " + config.adjustmentMode);
                targetSim  = currentSim;
                targetView = currentView;
            }
        }

        // FEATURE: mspt-variance — an unstable server (high stddev) gets nudged
        // down by max-decrease-step regardless of what proactive/reactive computed,
        // on top of whatever those already decided. This runs before clampStep so
        // the per-cycle step cap still applies uniformly afterwards.
        if (varianceOverload) {
            targetSim  = Math.max(ws.minSimDistance,  targetSim  - config.maxDecreaseStep);
            if (!ws.excludeView) {
                targetView = Math.max(ws.minViewDistance, targetView - config.maxDecreaseStep);
            }
        }

        // FIX/FEATURE: max-increase-step / max-decrease-step
        // Without this, proactive mode can recompute a wildly different target
        // (e.g. players suddenly clustering together) and jump straight from a
        // heavily-reduced distance to max in a single check — instantly re-overloading
        // the server, which then has to be walked back down one step at a time.
        // Clamp the change per check cycle to the configured step sizes instead.
        targetSim  = clampStep(currentSim,  targetSim,  config.maxIncreaseStep, config.maxDecreaseStep);
        targetView = clampStep(currentView, targetView, config.maxIncreaseStep, config.maxDecreaseStep);

        // FIX/FEATURE: prioritize-simulation-distance
        // When the server is overloaded and this is enabled, only reduce view
        // distance once simulation distance has already reached its minimum
        // for this world. Simulation distance has a bigger impact on TPS, and
        // touching view distance causes visible chunk flicker for players.
        // FIX: must also trigger on varianceOverload — the mspt-variance block above
        // force-decreases both sim and view whenever tick-to-tick variance is high,
        // even if the plain MSPT average is still under decreaseMsptThreshold. Without
        // checking varianceOverload here too, a variance-triggered decrease bypassed
        // this guard entirely and dropped view distance right alongside sim.
        if (config.prioritizeSimulationDistance && (currentMspt > config.decreaseMsptThreshold || varianceOverload)) {
            boolean simAtMinimum = currentSim <= ws.minSimDistance || ws.excludeSimulation;
            if (!simAtMinimum && targetView < currentView) {
                // Sim still has room to shrink further — hold view distance steady this cycle
                targetView = currentView;
            }
            // if sim is already at minimum (or excluded), view is allowed to shrink normally
        }

        // Clamp to min/max
        if (!ws.excludeSimulation) {
            targetSim = Math.max(ws.minSimDistance, Math.min(ws.maxSimDistance, targetSim));
        } else {
            targetSim = currentSim;
        }
        if (!ws.excludeView) {
            targetView = Math.max(ws.minViewDistance, Math.min(ws.maxViewDistance, targetView));
        } else {
            targetView = currentView;
        }

        // neverReduceBelowPlayers
        // FIX: previously ran unconditionally, so an excluded dimension (excludeSimulation/
        // excludeView == true, which forces target = current a few lines above) could still
        // get bumped up here based on player count — silently reintroducing management for
        // a value the admin explicitly excluded. Only applies to non-excluded values now.
        if (ws.neverReduceBelowPlayers) {
            int inWorld = world.getPlayers().size();
            if (!ws.excludeSimulation) {
                targetSim = Math.max(targetSim, inWorld);
                targetSim = Math.min(targetSim, ws.maxSimDistance);
            }
            if (!ws.excludeView) {
                targetView = Math.max(targetView, inWorld);
                targetView = Math.min(targetView, ws.maxViewDistance);
            }
        }

        // FIX: View >= Sim invariant must be enforced LAST, after neverReduceBelowPlayers
        // may have raised targetSim again — otherwise targetSim could end up greater than
        // targetView (an invalid state Minecraft doesn't expect: view must be >= sim).
        if (!ws.excludeView) {
            targetView = Math.max(targetView, targetSim);
            targetView = Math.min(targetView, ws.maxViewDistance); // re-clamp in case this pushed it over max
            if (targetView < targetSim) {
                // maxViewDistance is configured lower than the sim distance we need — reduce sim to match
                targetSim = targetView;
            }
        }

        return new int[]{targetSim, targetView};
    }

    // -------------------------------------------------------------------------
    // Per-world check
    // -------------------------------------------------------------------------

    // Applies one world's own effective check interval (dispatched from tick()); uses
    // the cached global snapshot rather than recomputing MSPT/weightSum itself, so
    // worlds checked at different cadences still see a consistent picture between
    // global refreshes.
    private void checkWorld(World world, WorldSettings ws) {
        // Apply temporary override
        if (temporaryOverrides.containsKey(world.getName())) {
            long[] ov = temporaryOverrides.get(world.getName());
            applyDistances(world, (int) ov[0], (int) ov[1], false);
            return;
        }

        double currentMspt = cachedMspt;
        boolean varianceOverload = cachedVarianceOverload;
        double weightSum = cachedWeightSum;

        int currentSim  = world.getSimulationDistance();
        int currentView = world.getViewDistance();

        // Same target-calculation pipeline computePlan() uses for its preview — shared
        // via computeTarget() so the two can never drift apart.
        int[] target = computeTarget(world, ws, currentSim, currentView, currentMspt, varianceOverload, weightSum);
        int targetSim  = target[0];
        int targetView = target[1];

        String key = world.getName();

        // FIX/FEATURE: revert-increase-if-overloaded
        // If we increased this world last check and it's now immediately overloaded,
        // roll straight back to the pre-increase distance instead of crawling down
        // one step at a time through the normal decrease-counter delay.
        if (config.revertIncreaseIfOverloaded && pendingIncreaseRevert.containsKey(key)) {
            int[] preIncrease = pendingIncreaseRevert.remove(key);
            if (currentMspt > config.decreaseMsptThreshold || varianceOverload) {
                applyDistances(world, preIncrease[0], preIncrease[1], true);
                increaseCounters.put(key, 0);
                decreaseCounters.put(key, 0);
                revertEventCount++;
                return; // skip normal calculation this cycle, we just reverted
            }
        }

        // FIX: previously classified the whole world as "increase" or "decrease" based on
        // sim/view combined, so a mixed change (e.g. sim wants to rise while view wants to
        // fall — possible with prioritize-simulation-distance / neverReduceBelowPlayers edge
        // cases) could be misclassified as a pure decrease and skip the passed-checks-for-increase
        // confirmation delay entirely for the rising value. Any pending increase in EITHER value
        // now has to clear the confirmation delay before ANY change (including decreases) is applied.
        boolean simIncreasing  = targetSim  > currentSim;
        boolean viewIncreasing = targetView > currentView;
        boolean simDecreasing  = targetSim  < currentSim;
        boolean viewDecreasing = targetView < currentView;
        boolean anyIncrease    = simIncreasing || viewIncreasing;
        boolean anyDecrease    = simDecreasing || viewDecreasing;

        // FEATURE: mspt-variance / block-increase-on-high-variance — even if the
        // computed target moved up, refuse to actually apply an increase while the
        // server is tick-unstable, regardless of the passed-checks-for-increase delay.
        if (varianceOverload && config.msptVarianceBlockIncrease && anyIncrease && !anyDecrease) {
            increaseCounters.put(key, 0);
            return;
        }

        if (anyDecrease) {
            // A decrease anywhere takes priority and applies on its own delay,
            // but never lets an unconfirmed increase ride along with it.
            decreaseCounters.merge(key, 1, Integer::sum);
            increaseCounters.put(key, 0);
            if (decreaseCounters.get(key) >= config.passedChecksForDecrease) {
                int applySim  = simIncreasing  ? currentSim  : targetSim;
                int applyView = viewIncreasing ? currentView : targetView;
                applyDistances(world, applySim, applyView, true);
                decreaseCounters.put(key, 0);
            }
        } else if (anyIncrease) {
            increaseCounters.merge(key, 1, Integer::sum);
            decreaseCounters.put(key, 0);
            if (increaseCounters.get(key) >= config.passedChecksForIncrease) {
                if (config.msptPredictionEnabled && wouldPredictionBlock(targetSim)) {
                    // Prediction blocks the increase – wait
                } else {
                    if (config.revertIncreaseIfOverloaded) {
                        pendingIncreaseRevert.put(key, new int[]{currentSim, currentView});
                    }
                    applyDistances(world, targetSim, targetView, true);
                    increaseCounters.put(key, 0);
                }
            }
        } else {
            increaseCounters.put(key, 0);
            decreaseCounters.put(key, 0);
        }
    }

    // -------------------------------------------------------------------------
    // Per-player fixed view distance (permission-based)
    // -------------------------------------------------------------------------

    // FEATURE: lets specific players (mods, streamers, etc.) keep a fixed client-side
    // view distance regardless of the world's globally-managed view distance. Uses
    // Paper's per-player Player#setViewDistance, which only affects that player's
    // client-sent chunks — it does NOT change World#getViewDistance or the server-side
    // ticking/chunk-loading budget the rest of this plugin manages. Permission format:
    // "<permission-prefix><value>", e.g. "viewdistancetweaks.fixed.20" -> view distance 20.
    // If a player holds several such permissions, the highest value wins.
    public void applyPerPlayerFixedView() {
        for (Player player : Bukkit.getOnlinePlayers()) {
            applyPerPlayerFixedView(player);
        }
    }

    // FIX: World#setViewDistance (called from applyDistances()) resets EVERY player in
    // that world back to the world's own view distance — including players who hold a
    // fixed-view permission — so a fixed-view player's client visibly flashes to the new
    // world distance until the next scheduled applyPerPlayerFixedView() call re-corrects
    // it (previously up to ticks-per-check, ~30s, later). Callers that change a world's
    // view distance, or that observe a player entering a freshly-managed context (join,
    // world change), should call this immediately afterwards instead of waiting.
    public void applyPerPlayerFixedView(Player player) {
        if (!config.perPlayerFixedViewEnabled) return;
        int fixedView = -1;
        for (PermissionAttachmentInfo info : player.getEffectivePermissions()) {
            if (!info.getValue()) continue;
            String perm = info.getPermission();
            if (!perm.startsWith(config.perPlayerFixedViewPermPrefix)) continue;
            String suffix = perm.substring(config.perPlayerFixedViewPermPrefix.length());
            int value = parseInt(suffix, -1);
            if (value >= 2) fixedView = Math.max(fixedView, value);
        }
        if (fixedView >= 2) {
            try {
                if (player.getViewDistance() != fixedView) {
                    player.setViewDistance(fixedView);
                }
            } catch (Throwable ignored) {
                // Player#setViewDistance not available on this server jar/version — skip silently
            }
        }
    }

    // -------------------------------------------------------------------------
    // Calculations
    // -------------------------------------------------------------------------

    // FIX: chunkWeight now actually determines this world's share of the global budget,
    // instead of being computed into an unused "totalTicking" sum. weightSum is the sum
    // of (chunkWeight * priorityMultiplier) across all worlds that currently have players.
    private int calcProactiveSimDist(World world, WorldSettings ws, double weightSum) {
        if (ws.excludeSimulation) return world.getSimulationDistance();
        int inWorld = world.getPlayers().size();
        if (inWorld == 0) return ws.maxSimDistance;

        double myWeight   = ws.chunkWeight * (ws.priorityWorld ? 1.5 : 1.0);
        // This world's share of the global budget, proportional to its own weight
        int    allowedTicking = (int) (config.globalTickingChunkTarget * myWeight / weightSum);

        // (2d+1)^2 * inWorld = allowedTicking  =>  d = (sqrt(allowedTicking/inWorld) - 1) / 2
        double d = (Math.sqrt((double) allowedTicking / inWorld) - 1.0) / 2.0;
        return Math.max((int) Math.round(d), ws.minSimDistance);
    }

    private int calcProactiveViewDist(World world, WorldSettings ws, double weightSum, int simDist) {
        if (ws.excludeView) return world.getViewDistance();
        int inWorld = world.getPlayers().size();
        if (inWorld == 0) return ws.maxViewDistance;

        double myWeight          = ws.chunkWeight * (ws.priorityWorld ? 1.5 : 1.0);
        int    allowedNonTicking = (int) (config.globalNonTickingChunkTarget * myWeight / weightSum);

        // ((2v+1)^2 - (2s+1)^2) * inWorld = allowedNonTicking
        double simSide = 2.0 * simDist + 1.0;
        double rhs     = (double) allowedNonTicking / inWorld + simSide * simSide;
        double v       = (Math.sqrt(Math.max(rhs, 0)) - 1.0) / 2.0;
        return Math.max((int) Math.round(v), simDist);
    }

    // FIX: previously always returned current +/- 1 regardless of max-increase-step /
    // max-decrease-step, meaning those config options had no effect in reactive mode
    // (the later clampStep() call can only shrink a change, never grow one, so a
    // hardcoded +/-1 here made the step-size settings pointless). Now scales the step
    // with how far MSPT is past the threshold, then still respects the configured caps.
    private int calcReactiveDist(int current, int min, int max, double mspt) {
        if (mspt > config.decreaseMsptThreshold && current > min) {
            // Every 5ms over the threshold adds one extra step, capped by maxDecreaseStep.
            // E.g. threshold 47, mspt 62 -> 15ms over -> 1 + 3 = 4, capped to maxDecreaseStep.
            double msOver = mspt - config.decreaseMsptThreshold;
            int step = 1 + (int) Math.floor(msOver / 5.0);
            step = Math.min(Math.max(step, 1), config.maxDecreaseStep);
            return Math.max(current - step, min);
        }
        if (mspt < config.increaseMsptThreshold && current < max) {
            double msUnder = config.increaseMsptThreshold - mspt;
            int step = 1 + (int) Math.floor(msUnder / 5.0);
            step = Math.min(Math.max(step, 1), config.maxIncreaseStep);
            return Math.min(current + step, max);
        }
        return current;
    }

    // FIX/FEATURE: limits how far target can move away from current in a single
    // check cycle, independently for increases and decreases (max-increase-step /
    // max-decrease-step in config). Prevents proactive-mode target recalculations
    // from causing a sudden large jump (e.g. straight to max) in one step.
    private int clampStep(int current, int target, int maxIncrease, int maxDecrease) {
        if (target > current) {
            return Math.min(target, current + maxIncrease);
        } else if (target < current) {
            return Math.max(target, current - maxDecrease);
        }
        return target;
    }

    private boolean wouldPredictionBlock(int newSim) {
        if (msptChunkHistory.size() < config.msptPredictionMinSamples) return false;

        int    players   = Math.max(Bukkit.getOnlinePlayers().size(), 1);
        double newChunks = Math.pow(2.0 * newSim + 1, 2) * players;

        double sumX = 0, sumY = 0, sumXY = 0, sumX2 = 0;
        int n = msptChunkHistory.size();
        for (double[] s : msptChunkHistory) {
            sumX  += s[0];
            sumY  += s[1];
            sumXY += s[0] * s[1];
            sumX2 += s[0] * s[0];
        }
        double denom = n * sumX2 - sumX * sumX;
        if (Math.abs(denom) < 1e-9) return false;

        double slope     = (n * sumXY - sumX * sumY) / denom;
        double intercept = (sumY - slope * sumX) / n;
        double predicted = intercept + slope * newChunks;
        return predicted >= config.decreaseMsptThreshold;
    }

    // -------------------------------------------------------------------------
    // Chunk counting
    // -------------------------------------------------------------------------

    public int[] countChunks(World world, WorldSettings ws) {
        int sim     = world.getSimulationDistance();
        int view    = world.getViewDistance();
        int players = world.getPlayers().size();
        if (players == 0) return new int[]{0, 0};
        int ticking    = (int) (Math.pow(2.0 * sim  + 1, 2) * players);
        int nonTicking = (int) ((Math.pow(2.0 * view + 1, 2) - Math.pow(2.0 * sim + 1, 2)) * players);
        return new int[]{Math.max(ticking, 0), Math.max(nonTicking, 0)};
    }

    // -------------------------------------------------------------------------
    // Applying distances
    // -------------------------------------------------------------------------

    public void applyDistances(World world, int simDist, int viewDist, boolean log) {
        int     oldSim  = world.getSimulationDistance();
        int     oldView = world.getViewDistance();
        boolean changed = false;

        WorldSettings ws = config.getSettings(world.getName());

        if (!ws.excludeSimulation && simDist != oldSim) {
            world.setSimulationDistance(simDist);
            changed = true;
        }
        boolean viewChanged = !ws.excludeView && viewDist != oldView;
        if (viewChanged) {
            world.setViewDistance(viewDist);
            changed = true;
        }
        if (!changed) return;

        // FIX: re-apply fixed-view overrides right away instead of waiting for the next
        // scheduled cycle — World#setViewDistance() above just reset every player in this
        // world (including fixed-view ones) back to the world's new default.
        if (viewChanged && config.perPlayerFixedViewEnabled) {
            for (Player player : world.getPlayers()) {
                applyPerPlayerFixedView(player);
            }
        }

        if (log && config.logChanges) {
            plugin.getLogger().info(String.format("[%s] Sim: %d→%d | View: %d→%d",
                    world.getName(), oldSim, simDist, oldView, viewDist));
        }
        if (config.announceChangesInChat) {
            String msg = colorize(config.announceFormat
                    .replace("{world}",   world.getName())
                    .replace("{oldSim}",  String.valueOf(oldSim))
                    .replace("{newSim}",  String.valueOf(simDist))
                    .replace("{oldView}", String.valueOf(oldView))
                    .replace("{newView}", String.valueOf(viewDist)));
            // FIX: only send if players are online and have permission
            Bukkit.getOnlinePlayers().stream()
                    .filter(p -> p.hasPermission("viewdistancetweaks.notify"))
                    .forEach(p -> p.sendMessage(msg));
        }
    }

}
