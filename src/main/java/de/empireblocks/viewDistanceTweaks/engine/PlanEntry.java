package de.empireblocks.viewDistanceTweaks.engine;

/**
 * Result of computing what SHOULD happen to a world, without applying it.
 * Used both by {@link DistanceEngine#runCheck()} (which applies it) and by
 * /vdt simulate (which only displays it, via {@link DistanceEngine#computePlan}).
 * Keeping this a pure data holder means the two code paths can never drift apart.
 */
public final class PlanEntry {
    public final String world;
    public final int currentSim, currentView;
    public final int targetSim, targetView;      // final computed target, before counter-delay gating
    public final boolean wouldApplyNow;           // true if this would actually be applied this cycle
    public final String reason;                   // human-readable explanation

    PlanEntry(String world, int currentSim, int currentView, int targetSim, int targetView,
              boolean wouldApplyNow, String reason) {
        this.world = world;
        this.currentSim = currentSim;
        this.currentView = currentView;
        this.targetSim = targetSim;
        this.targetView = targetView;
        this.wouldApplyNow = wouldApplyNow;
        this.reason = reason;
    }
}
