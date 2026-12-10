package dev.paperstream.viewdistancetweaks.engine;

// What SHOULD happen to a world, without applying it - shared by runCheck() and /vdt simulate
// so the two can't drift apart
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
