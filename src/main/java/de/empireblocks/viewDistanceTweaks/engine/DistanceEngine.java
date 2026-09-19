package de.empireblocks.viewDistanceTweaks.engine;

import de.empireblocks.viewDistanceTweaks.config.VdtConfig;
import de.empireblocks.viewDistanceTweaks.config.WorldSettings;
import de.empireblocks.viewDistanceTweaks.util.MemoryMonitor;
import de.empireblocks.viewDistanceTweaks.util.DistanceWriterScanner;
import de.empireblocks.viewDistanceTweaks.util.SchedulerAdapter;
import static de.empireblocks.viewDistanceTweaks.util.TextUtil.colorize;
import static de.empireblocks.viewDistanceTweaks.util.TextUtil.parseInt;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.permissions.PermissionAttachmentInfo;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;
import java.util.function.ObjIntConsumer;
import java.util.function.Supplier;
import java.util.function.ToIntFunction;

// works out target sim/view distance per world and applies it, subject to confirmation
// delays, step caps, MSPT prediction and variance overload. computePlan() is the same
// calculation without the side effects, used for /vdt simulate so the two can't drift apart.
// tick() runs every tick and dispatches per-world checks on each world's own interval;
// the shared stuff (avg MSPT, variance, chunk-budget weights) only refreshes on the global
// interval in refreshGlobalSnapshot() and gets cached for whichever world checks next
public final class DistanceEngine {

    // Bounds Minecraft accepts for a view/simulation distance. Anything outside this range
    // makes the setter throw - for World#setViewDistance just as much as for the per-player
    // one, which is what these constants used to be named after.
    //
    // FIX: only the per-player path respected them, because that is where the problem was
    // first noticed (2.5, an out-of-range permission value). World#setViewDistance has the
    // same [2, 32] range and nothing enforced it, so /vdt viewdistance 53 threw out of
    // CraftWorld - and, worse, the override had already been stored, so checkWorld()
    // re-applied it and threw again on every cycle, taking the rest of tick() with it.
    // Enforced centrally in applyDistances() now, which every world-level change goes
    // through, so no caller can put the engine in that state again.
    public static final int MIN_DISTANCE = 2;
    public static final int MAX_DISTANCE = 32;

    // How often the per-player override sweep re-evaluates permissions (in ticks).
    // Only needed to catch permissions granted/revoked mid-session - join, respawn,
    // world change and world-distance changes all re-apply immediately via their own
    // hooks - so 5s feels instant without scanning permissions every tick.
    private static final int FIXED_VIEW_CHECK_INTERVAL = 100;

    // How many applied changes /vdt history keeps.
    private static final int HISTORY_SIZE = 20;

    private final JavaPlugin plugin;
    private final VdtConfig config;
    private final MsptTracker msptTracker;
    private final PerWorldMsptTracker perWorldMspt;
    private final SchedulerAdapter scheduler;

    // 2.7 subsystems. Each answers one narrow question the core loop then acts on.
    private final AfkTracker        afkTracker;
    private final PingTracker       pingTracker;
    private final ChunkGenTracker   chunkGenTracker;
    private final ClusterAnalyzer   clusterAnalyzer;
    private final EmergencyRelief   emergencyRelief;
    private final ComplexityWeigher complexityWeigher;
    private final PreGenerator      preGenerator;
    private final VectorPreloader   vectorPreloader;
    private final PlayerSnapshot    playerSnapshot;

    // Cached once per global refresh so every world's check sees the same figure.
    // FIX: this used to start at a literal 100.0, which /vdt status printed verbatim until
    // the first check ran - up to start-delay after every boot and every reload, two minutes
    // out of the box. The same line already showed the real live-heap figure beside it, so
    // it contradicted itself ("100.0% ... 392MB live / 2048MB"). Seeded from an actual
    // reading instead, which on a fresh server is a high number anyway - so nothing blocks
    // before a measurement exists, which is what the literal was there for.
    private double cachedFreeMemoryPercent = MemoryMonitor.freePercent();

    // FIX (2.7.1): the cluster bonus was recomputed on every call - twice per world per
    // check (sim formula and view formula) plus once per /vdt status - and each call runs
    // O(n^2) clustering over that world's players. Computed once per cycle now, like MSPT.
    private final Map<String, Integer> cachedClusterBonus = new HashMap<>();

    private final Map<String, Integer> increaseCounters = new HashMap<>();
    private final Map<String, Integer> decreaseCounters = new HashMap<>();
    // FIX/FEATURE: revert-increase-if-overloaded - tracks worlds where an increase
    // was just applied, along with the sim/view distance from before that increase,
    // so a sudden overload on the very next check can be rolled back immediately
    // instead of waiting through the normal passed-checks-for-decrease delay.
    private final Map<String, int[]>  pendingIncreaseRevert = new HashMap<>();
    private final Map<String, long[]> temporaryOverrides    = new HashMap<>();

    // What WE last wrote to each world, as {sim, view}. Read back at the start of the next
    // apply: if the world no longer holds it, something else on the server writes these
    // too, and the plugin has been overwriting it every cycle without ever saying so.
    private final Map<String, int[]>   lastApplied       = new HashMap<>();
    private final Map<String, Integer> contestedCounters = new HashMap<>();
    /** Worlds the engine has stopped fighting over, until a reload or a manual change. */
    private final Map<String, int[]>   contestedWorlds   = new HashMap<>();

    /**
     * How many cycles in a row a world may come back changed before the engine gives up
     * on it. Three is enough to rule out a one-off (a world reload, an admin's own
     * command) while still reaching the log within two minutes at the default interval.
     */
    private static final int CONTESTED_THRESHOLD = 3;

    /** The jar scan runs once per server start: twenty contested worlds share one answer. */
    private boolean writerScanDone = false;

    // Per-world ticks-since-last-check, used by the tick dispatcher to honor each
    // world's own effective check interval.
    private final Map<String, Integer> worldCheckCounters = new HashMap<>();

    // Recent (chunkCount, mspt) samples used by the MSPT-prediction linear regression
    // in wouldPredictionBlock(); refreshed on the global interval in refreshGlobalSnapshot().
    private final LinkedList<double[]> msptChunkHistory = new LinkedList<>();

    private long    tickCounter         = 0;
    private boolean startupGraceActive  = false;
    private long    startupGraceEndTick = 0;

    // Tick the start-delay is measured from - reset by armSchedule() so /vdt enable and
    // /vdt reload each honor start-delay again, same as recreating the old BukkitTask did.
    private long enableTick = 0;

    // Ticks since the last refreshGlobalSnapshot() call.
    private long globalCycleCounter = 0;

    // Ticks since the last per-player fixed-view sweep. Deliberately separate from
    // globalCycleCounter: that one only advances once the engine is past start-delay
    // and startup-grace, which the fixed-view feature must not wait for.
    private int fixedViewCycleCounter = 0;

    // Ticks since the last player-position snapshot. Deliberately separate from
    // globalCycleCounter for the same reason fixedViewCycleCounter is: everything that
    // reads the snapshot has to keep working while the distance engine itself is idle.
    private int snapshotCycleCounter = 0;

    // The two permission-driven per-player overrides. See PerPlayerOverride at the
    // bottom of this class for why they need to remember what they applied.
    // Built in the constructor, not here: their suppliers read `config`, which a field
    // initializer would capture before the constructor has assigned it.
    private final PerPlayerOverride fixedView;
    private final PerPlayerOverride fixedSim;

    // Ring buffer behind /vdt history - the last HISTORY_SIZE applied changes, so an
    // admin can answer "why is my view distance 6 right now?" after the fact.
    private final LinkedList<HistoryEntry> history = new LinkedList<>();

    // Cached shared aggregates, refreshed on the global interval and reused by whichever
    // world's own interval fires in between refreshes.
    private double  cachedMspt            = 50.0;
    private double  cachedMsptStdDev      = 0.0;
    private boolean cachedVarianceOverload = false;
    private double  cachedWeightSum       = 0.0001;
    // How many worlds are competing for the tick. Attribution is relative to an even split
    // between these, so it has to be counted on the same cadence as everything else.
    private int     cachedActiveWorlds    = 1;

    // bStats: how often revert-increase-if-overloaded has fired since the last bStats
    // submission. Reset every time it's read - see getAndResetRevertEventCount().
    // volatile: written on the main thread in checkWorld(), read by bStats' own timer thread
    private volatile int revertEventCount = 0;

    public DistanceEngine(JavaPlugin plugin, VdtConfig config, MsptTracker msptTracker,
                          SchedulerAdapter scheduler) {
        // An un-started tracker reports itself inactive, and every attribution factor it
        // returns is 1.0 - i.e. plain server-wide behaviour. That is what makes this
        // overload safe for callers that do not care about per-world attribution.
        this(plugin, config, msptTracker, scheduler, new PerWorldMsptTracker(plugin, config));
    }

    public DistanceEngine(JavaPlugin plugin, VdtConfig config, MsptTracker msptTracker,
                          SchedulerAdapter scheduler, PerWorldMsptTracker perWorldMspt) {
        this.plugin = plugin;
        this.config = config;
        this.msptTracker = msptTracker;
        this.perWorldMspt = perWorldMspt;
        this.scheduler = scheduler;

        this.afkTracker        = new AfkTracker(plugin, config);
        this.pingTracker       = new PingTracker(config);
        this.chunkGenTracker   = new ChunkGenTracker(config);
        this.clusterAnalyzer   = new ClusterAnalyzer(config);
        this.emergencyRelief   = new EmergencyRelief(plugin, config);
        this.complexityWeigher = new ComplexityWeigher(config, scheduler);
        this.playerSnapshot    = new PlayerSnapshot(scheduler, afkTracker, pingTracker);
        this.preGenerator      = new PreGenerator(plugin, config, msptTracker, chunkGenTracker, scheduler);
        this.vectorPreloader   = new VectorPreloader(plugin, config, msptTracker, scheduler);

        this.fixedView = new PerPlayerOverride(
                "per-player-fixed-view-distance", "Player#setViewDistance",
                () -> config.perPlayerFixedViewEnabled,
                () -> config.perPlayerFixedViewPermPrefix,
                World::getViewDistance,
                Player::setViewDistance,
                () -> config.afkViewDistance,
                () -> config.pingViewDistance);

        this.fixedSim = new PerPlayerOverride(
                "per-player-fixed-simulation-distance", "Player#setSimulationDistance",
                () -> config.perPlayerFixedSimEnabled,
                () -> config.perPlayerFixedSimPermPrefix,
                World::getSimulationDistance,
                Player::setSimulationDistance,
                () -> config.afkSimDistance,
                () -> config.pingSimDistance);
    }

    // -------------------------------------------------------------------------
    // Tick dispatcher
    // -------------------------------------------------------------------------

    /** (Re)arms the check schedule: start-delay counts from now, per-world phase resets. */
    public void armSchedule() {
        enableTick = tickCounter;
        worldCheckCounters.clear();
        // FIX: starting this at 0 meant the shared snapshot (MSPT, weightSum, variance) was
        // only refreshed one full ticks-per-check AFTER the start delay. A world configured
        // with its own, shorter ticks-per-check fired its first check before that and ran on
        // the initial placeholders - cachedMspt 50.0, which is above the default decrease
        // threshold, so it "helpfully" cut distances on a server that was perfectly fine, with
        // a weightSum of 0.0001 feeding the proactive formula on top. Priming the counter makes
        // the first eligible tick refresh before any world check runs.
        globalCycleCounter = config.ticksPerCheck;
    }

    /** Called once per server tick. Advances the clock, expires overrides, dispatches checks. */
    public void tick() {
        tickCounter++;
        msptTracker.sampleTick();
        chunkGenTracker.tick();
        // FEATURE: memory-safeguard - the free-heap figure is a low-water mark over the last
        // minute, so it has to be fed far more often than the check cycle that reads it.
        // Sampled here, in front of every return below, for the same reason the MSPT average
        // is: a figure built only from moments the engine was active would describe those
        // moments rather than the server.
        MemoryMonitor.sample();

        // Both run before the plugin-enabled / start-delay / startup-grace returns below.
        // They are independent of distance management: pre-generation is most useful on a
        // server that is idle (which is exactly when the distance engine has nothing to do),
        // and gating them on the same conditions would mean an empty server never
        // pre-generates at all. Each carries its own enable flag and its own throttling.
        preGenerator.tick();
        vectorPreloader.tick();
        if (!temporaryOverrides.isEmpty()) {
            temporaryOverrides.entrySet().removeIf(e -> tickCounter >= e.getValue()[2]);
        }

        // FIX: the per-player overrides are client-side and have nothing to do with the
        // world-management engine, but they used to sit at the BOTTOM of tick(), behind the
        // plugin-enabled / start-delay / startup-grace returns below. With the default config
        // that meant they did nothing for the first ~7 minutes after a restart (start-delay
        // 2400 + startup-grace 6000 ticks), and nothing at all while the plugin itself was
        // disabled - which is exactly the "permission does nothing" report. They also
        // piggybacked on globalCycleCounter, which only advances past those returns.
        // Own counter, before the returns, now.
        // FIX: the snapshot used to be refreshed inside refreshGlobalSnapshot(), which sits
        // behind the plugin-enabled / start-delay / startup-grace returns below - while the
        // AFK sweep that feeds off it deliberately runs in front of them. So during the
        // five minutes of startup grace, throughout start-delay, and for as long as the
        // plugin was disabled, the throttle was actively changing player distances while
        // /vdt status reported "AFK players throttled: 0" and /vdt status --fixed listed
        // nothing at all, because every entry it reads comes from this map. Refreshed on
        // its own counter, in front of the same returns, now.
        if (++snapshotCycleCounter >= FIXED_VIEW_CHECK_INTERVAL) {
            snapshotCycleCounter = 0;
            if (needsPlayerSnapshot()) playerSnapshot.refresh();
        }

        // FIX (2.7.1): afkThrottleEnabled was missing from this gate, so a server that
        // enabled ONLY afk-player-throttling - with both per-player-fixed features left at
        // their default false - never ran the sweep and the throttle silently did nothing.
        // Same failure shape as the 2.5 fixed-view bug: a feature gated on an unrelated flag.
        // ping-throttling is added to the same gate for the same reason, from day one.
        if (config.perPlayerFixedViewEnabled || config.perPlayerFixedSimEnabled
                || config.afkThrottleEnabled || config.pingThrottleEnabled || hasPerPlayerOverrides()) {
            if (++fixedViewCycleCounter >= FIXED_VIEW_CHECK_INTERVAL) {
                fixedViewCycleCounter = 0;
                applyPerPlayerOverrides();
            }
        }

        // FIX (2.7.1): emergency relief used to be evaluated only inside checkWorld(),
        // which sits behind the returns below. Running /vdt disable while relief was
        // engaged therefore left the world's weather cleared and its daylight cycle
        // frozen indefinitely - only a reload or restart brought them back.
        if (!config.pluginEnabled && emergencyRelief.hasActive()) {
            emergencyRelief.restoreAll();
        }

        // Lifting relief cannot depend on reaching the end of checkWorld(): six branches
        // return before that, and two of them stay reachable while relief is engaged. See
        // EmergencyRelief#releaseRecovered.
        // FEATURE: per-world-mspt - same scale the engage side uses, see releaseRecovered().
        emergencyRelief.releaseRecovered(cachedMspt,
                w -> perWorldMspt.effectiveMspt(w, cachedMspt, cachedActiveWorlds));

        if (!config.pluginEnabled) return;
        if (tickCounter - enableTick < config.startDelay) return;

        // FEATURE: startup-grace - hold at the fixed grace distances until the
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
    }

    /**
     * Drops every per-world entry for a world that is no longer loaded.
     *
     * FIX: all of these are keyed by world name and nothing ever removed them. On a server
     * that creates and discards worlds at runtime - minigame arenas, per-player plots - the
     * maps grew for the lifetime of the process. Each entry is tiny, but nothing bounded it.
     */
    public void forgetWorld(String worldName) {
        increaseCounters.remove(worldName);
        decreaseCounters.remove(worldName);
        worldCheckCounters.remove(worldName);
        pendingIncreaseRevert.remove(worldName);
        cachedClusterBonus.remove(worldName);
        temporaryOverrides.remove(worldName);
        lastApplied.remove(worldName);
        contestedCounters.remove(worldName);
        contestedWorlds.remove(worldName);
        // Keyed by world name for the same reason and forgotten for the same reason.
        complexityWeigher.forget(worldName);
        chunkGenTracker.forget(worldName);
    }

    public long getTickCounter() {
        return tickCounter;
    }

    // Worlds with at least one player - what per-world MSPT attribution splits the tick
    // between. Never below 1, so callers can divide by it without guarding.
    static int countActiveWorlds() {
        int active = 0;
        for (World world : Bukkit.getWorlds()) {
            if (!world.getPlayers().isEmpty()) active++;
        }
        return Math.max(active, 1);
    }

    // The count the last refresh judged by. Anything reporting on a decision the engine has
    // already made must read this instead of counting again - between two refreshes the live
    // number can have moved while the engine is still acting on this one.
    public int getActiveWorlds() {
        return cachedActiveWorlds;
    }

    // -1 if disabled, so callers can tell "not scheduled" apart from "0 ticks left"
    public long getTicksUntilNextCheck(String worldName) {
        if (!config.pluginEnabled) return -1;
        long delayRemaining = (enableTick + config.startDelay) - tickCounter;
        if (delayRemaining > 0) return delayRemaining;

        WorldSettings ws = config.getSettings(worldName);
        int interval = ws.effectiveTicksPerCheck(config);
        int elapsed = worldCheckCounters.getOrDefault(worldName, 0);
        return Math.max(interval - elapsed, 0);
    }

    // bStats: events since the last read, resets on read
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

    // FEATURE: startup-grace - force a low sim/view distance immediately on enable,
    // so the server never jumps straight to max (and potentially crashes/overloads)
    // before the normal proactive/reactive logic has had a chance to observe real load.
    // The grace period ends startupGraceDurationTicks after plugin enable; tick()
    // then takes back over as usual (clampStep already limits how fast it can climb).
    public void applyStartupGrace() {
        // FIX: grace forces distances DOWN and relies on the normal check cycle to walk them
        // back up afterwards. Under adjustment-mode: off that cycle returns before it computes
        // anything, so nothing ever raised them again and the server stayed pinned to the
        // grace values for the rest of its uptime - with no log line saying why. Grace is part
        // of distance management, so "off" has to mean it never fires either.
        if (config.adjustmentMode.equals("off")) {
            plugin.getLogger().info("Startup grace skipped: adjustment-mode is off.");
            return;
        }
        startupGraceActive  = true;
        // Measured from now rather than from tick 0. The two are the same on the only call
        // site there is today - onEnable(), where tickCounter is still 0 - but a duration
        // stored as an absolute tick is only correct for that one caller, and tick() compares
        // it against a counter that never resets. Anything calling this later (an /vdt enable
        // that wanted grace back, say) would have set an end tick already in the past and the
        // grace period would have expired the instant it began.
        startupGraceEndTick = tickCounter + config.startupGraceDurationTicks;
        for (World world : Bukkit.getWorlds()) {
            WorldSettings ws = config.getSettings(world.getName());
            int sim  = ws.excludeSimulation ? world.getSimulationDistance() : Math.min(config.startupGraceSim,  ws.maxSimDistance);
            int view = ws.excludeView       ? world.getViewDistance()       : Math.max(sim, Math.min(config.startupGraceView, ws.maxViewDistance));
            applyDistances(world, sim, view, true, "startup grace period");
        }
        plugin.getLogger().info("Startup grace active: sim=" + config.startupGraceSim + ", view=" + config.startupGraceView
                + " for " + config.startupGraceDurationTicks + " ticks.");
    }

    // -------------------------------------------------------------------------
    // Temporary overrides (/vdt simulationdistance|viewdistance)
    // -------------------------------------------------------------------------

    public void setTemporaryOverride(String worldName, int simDist, int viewDist, long expiryTick) {
        temporaryOverrides.put(worldName, new long[]{simDist, viewDist, expiryTick});
        // Someone is setting this world by hand, which is a deliberate instruction and
        // outranks the engine's decision to stop managing it. If the conflict is still
        // there, the next few cycles will find it again and say so a second time.
        clearContested(worldName);
    }

    // used by /vdt reload - overrides without --duration are meant to hold until reload,
    // so reload has to actually clear them (setTemporaryOverride with Long.MAX_VALUE alone
    // never expires on its own)
    public void clearAllTemporaryOverrides() {
        temporaryOverrides.clear();
    }

    // -------------------------------------------------------------------------
    // Plan preview (/vdt simulate)
    // -------------------------------------------------------------------------

    // doesn't touch any actual distance or mutate counters, safe to call anytime (used by /vdt simulate).
    // since it skips the confirmation counters, "wouldApplyNow" means "if the delay were already
    // satisfied" - the reason string spells that out so admins aren't confused when a simulated
    // change doesn't show up live right after
    public List<PlanEntry> computePlan(String worldFilter) {
        List<PlanEntry> plan = new ArrayList<>();
        if (!config.pluginEnabled) return plan;

        double globalMspt  = msptTracker.getAverageMspt();
        double msptStdDev  = msptTracker.getMsptStdDev();
        boolean varianceOverload = config.msptVarianceEnabled
                && msptTracker.hasEnoughVarianceSamples()
                && msptStdDev > config.msptVarianceThreshold
                && globalMspt >= config.msptVarianceMinAvgMspt;

        // FEATURE: per-world-mspt - counted live rather than read from the cached snapshot
        // so the preview stands on its own and stays correct when it runs before the first
        // refresh has happened.
        int planActiveWorlds = countActiveWorlds();

        // FIX: this used to inline "chunkWeight * (priorityWorld ? 1.5 : 1)" while the live
        // path in refreshGlobalSnapshot() uses weightOf(), which additionally divides by the
        // complexity multiplier. With use-complexity-weighting on, the preview therefore
        // computed a different weightSum than the engine and showed targets that never
        // happened - the exact drift sharing computeTarget() is supposed to rule out.
        double totalWeight = 0.0;
        for (World world : Bukkit.getWorlds()) {
            WorldSettings ws = config.getSettings(world.getName());
            if (!world.getPlayers().isEmpty()) {
                totalWeight += weightOf(world, ws);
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

            // adjustment-mode: off - mirror checkWorld()'s early return so the preview
            // never suggests a target that checkWorld() would not actually apply.
            if (config.adjustmentMode.equals("off")) {
                plan.add(new PlanEntry(world.getName(), currentSim, currentView, currentSim, currentView,
                        false, "adjustment-mode is off - automatic distance management disabled"));
                continue;
            }

            // Same target-calculation pipeline the tick dispatcher uses (see checkWorld()) -
            // computeTarget() is shared so this preview can never drift from the real thing.
            // FEATURE: per-world-mspt - resolved per world for the same reason.
            double currentMspt = perWorldMspt.effectiveMspt(world, globalMspt, planActiveWorlds);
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
            if (currentMspt != globalMspt) {
                reason.append(String.format(" | per-world: carries %.0f%% of the tick, judged at %.1f instead of server-wide %.1f",
                        Math.max(perWorldMspt.shareOf(world), 0.0) * 100.0, currentMspt, globalMspt));
            }
            if (varianceOverload) {
                reason.append(String.format(" | high MSPT variance (stddev=%.1fms > %.1fms): forcing decrease",
                        msptStdDev, config.msptVarianceThreshold));
            }

            boolean simIncreasing  = targetSim  > currentSim;
            boolean viewIncreasing = targetView > currentView;
            boolean anyIncrease    = simIncreasing || viewIncreasing;
            boolean anyDecrease    = targetSim < currentSim || targetView < currentView;

            // Same veto list checkWorld() applies, from the same method - see increaseVeto().
            String veto = increaseVeto(world.getName(), varianceOverload, anyIncrease, anyDecrease);
            boolean blockedByPrediction = false;
            if (!anyDecrease && anyIncrease && config.msptPredictionEnabled) {
                blockedByPrediction = wouldPredictionBlock(targetSim);
            }

            boolean wouldApplyNow;
            if (veto != null) {
                wouldApplyNow = false;
                reason.append(" | ").append(veto);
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

    // Refreshes MSPT/variance/weightSum/prediction-history - everything that isn't
    // meaningful for a single world in isolation - on the global ticks-per-check
    // cadence. checkWorld() reuses whatever this last computed, however many (or few)
    // worlds fire their own check in between two refreshes.
    private void refreshGlobalSnapshot() {
        cachedMspt = msptTracker.getAverageMspt();
        cachedMsptStdDev = msptTracker.getMsptStdDev();
        // FEATURE: memory-safeguard - sampled here so every world's check in this cycle
        // sees one consistent figure instead of each re-reading a drifting value.
        cachedFreeMemoryPercent = MemoryMonitor.freePercent();
        // The snapshot both features below read is refreshed from tick(), on its own
        // cadence and in front of the returns this method sits behind - see there.
        // FEATURE: complexity-weighting - re-sample chunk complexity on the same cadence.
        complexityWeigher.refresh(Bukkit.getWorlds(), playerSnapshot);
        // FEATURE: density-based-scaling - same cadence, same reason: one consistent
        // figure per cycle instead of an O(n^2) recount per formula call.
        cachedClusterBonus.clear();
        if (config.densityScalingEnabled) {
            for (World w : Bukkit.getWorlds()) {
                cachedClusterBonus.put(w.getName(), clusterAnalyzer.bonusFor(playerSnapshot.inWorld(w.getName())));
            }
        }
        // FEATURE: mspt-variance - a server can look fine on average but still be
        // stuttering tick-to-tick. When enabled and stddev of recent tick times
        // exceeds variance-threshold, treat the server as overloaded for decrease
        // purposes (and optionally block increases), even if the plain average is
        // still under decrease-mspt-threshold.
        cachedVarianceOverload = config.msptVarianceEnabled
                && msptTracker.hasEnoughVarianceSamples()
                && cachedMsptStdDev > config.msptVarianceThreshold
                && cachedMspt >= config.msptVarianceMinAvgMspt;
        if (cachedVarianceOverload && config.logChanges) {
            plugin.getLogger().info(String.format("MSPT variance high (stddev=%.2fms > %.2fms threshold) - treating as overloaded.",
                    cachedMsptStdDev, config.msptVarianceThreshold));
        }

        int totalTicking    = 0;
        int totalNonTicking = 0;
        // FIX: sum of chunk-weight across worlds that actually have players, needed so
        // calcProactiveSimDist/ViewDist can give each world its correct weighted share
        // of the global budget (previously chunkWeight was only used to shrink the
        // *counted* totals, never to affect each world's own target).
        double totalWeight = 0.0;
        // FEATURE: per-world-mspt - activeWorlds is the divisor for "fair share". Counted
        // over worlds with players because those are the ones this engine actually adjusts;
        // counting empty worlds too would shrink every fair share and make every populated
        // world look like it is pulling more than its weight. Counted in this loop rather
        // than a second one because it is the same emptiness test totalWeight already needs.
        int activeWorlds = 0;
        for (World world : Bukkit.getWorlds()) {
            WorldSettings ws = config.getSettings(world.getName());
            int[] counts = countChunks(world, ws);
            totalTicking    += (int) (counts[0] * ws.chunkWeight);
            totalNonTicking += (int) (counts[1] * ws.chunkWeight);
            if (!world.getPlayers().isEmpty()) {
                totalWeight += weightOf(world, ws);
                activeWorlds++;
            }
        }
        cachedWeightSum = Math.max(totalWeight, 0.0001); // avoid division by zero
        cachedActiveWorlds = Math.max(activeWorlds, 1);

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
    // {targetSim, targetView} - NOT yet gated by the confirmation-counter/apply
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
                // Unreachable in practice - VdtConfig.validate() clamps adjustment-mode to
                // "mixed" for any unrecognized value before this ever runs. Kept as a safety
                // net so an invalid mode never silently applies a target.
                plugin.getLogger().warning("Unknown adjustment-mode: " + config.adjustmentMode);
                targetSim  = currentSim;
                targetView = currentView;
            }
        }

        // FEATURE: mspt-variance - an unstable server (high stddev) gets nudged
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
        // heavily-reduced distance to max in a single check - instantly re-overloading
        // the server, which then has to be walked back down one step at a time.
        // Clamp the change per check cycle to the configured step sizes instead.
        targetSim  = clampStep(currentSim,  targetSim,  config.maxIncreaseStep, config.maxDecreaseStep);
        targetView = clampStep(currentView, targetView, config.maxIncreaseStep, config.maxDecreaseStep);

        // FIX/FEATURE: prioritize-simulation-distance
        // When the server is overloaded and this is enabled, only reduce view
        // distance once simulation distance has already reached its minimum
        // for this world. Simulation distance has a bigger impact on TPS, and
        // touching view distance causes visible chunk flicker for players.
        // FIX: must also trigger on varianceOverload - the mspt-variance block above
        // force-decreases both sim and view whenever tick-to-tick variance is high,
        // even if the plain MSPT average is still under decreaseMsptThreshold. Without
        // checking varianceOverload here too, a variance-triggered decrease bypassed
        // this guard entirely and dropped view distance right alongside sim.
        if (config.prioritizeSimulationDistance && (currentMspt > config.decreaseMsptThreshold || varianceOverload)) {
            boolean simAtMinimum = currentSim <= ws.minSimDistance || ws.excludeSimulation;
            if (!simAtMinimum && targetView < currentView) {
                // Sim still has room to shrink further - hold view distance steady this cycle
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
        // get bumped up here based on player count - silently reintroducing management for
        // a value the admin explicitly excluded. Only applies to non-excluded values now.
        // FIX: this used to raise the target to the raw player count, running after
        // clampStep and after the min/max clamp, so it escaped both. A world with 20
        // players jumped from 4 to its maximum in a single cycle - with max-increase-step
        // at 1 - and did so even at 120ms MSPT, in every mode, because nothing downstream
        // could pull it back. The option is documented as "never lower the distance below
        // the current player count" and advertised for small servers, but as written it
        // forced distances UP, and the more players a world held the harder it pushed:
        // exactly backwards from what an overloaded server needs.
        //
        // It is a floor now, never a lift. The bound can never exceed the current value,
        // so it can only hold a decrease back - it cannot manufacture an increase, and
        // since the result always lies between target and current the step caps above
        // stay intact by construction.
        if (ws.neverReduceBelowPlayers) {
            int inWorld = world.getPlayers().size();
            if (!ws.excludeSimulation) {
                int floor = Math.min(Math.min(inWorld, currentSim), ws.maxSimDistance);
                targetSim = Math.max(targetSim, floor);
            }
            if (!ws.excludeView) {
                int floor = Math.min(Math.min(inWorld, currentView), ws.maxViewDistance);
                targetView = Math.max(targetView, floor);
            }
        }

        // FIX: View >= Sim invariant must be enforced LAST, after neverReduceBelowPlayers
        // may have raised targetSim again - otherwise targetSim could end up greater than
        // targetView (an invalid state Minecraft doesn't expect: view must be >= sim).
        if (!ws.excludeView) {
            targetView = Math.max(targetView, targetSim);
            targetView = Math.min(targetView, ws.maxViewDistance); // re-clamp in case this pushed it over max
            if (targetView < targetSim) {
                // maxViewDistance is configured lower than the sim distance we need - reduce sim to match
                targetSim = targetView;
            }
        }

        // FEATURE: profiles - a profile's hard cap is deliberately the LAST word, applied
        // after every other rule, so "max-view-distance-cap: 8" during an event genuinely
        // means 8 and can't be undone by never-reduce-below-players or the view>=sim rule.
        if (config.profileMaxSimCap > 0 && !ws.excludeSimulation) {
            targetSim = Math.min(targetSim, config.profileMaxSimCap);
        }
        if (config.profileMaxViewCap > 0 && !ws.excludeView) {
            targetView = Math.min(targetView, config.profileMaxViewCap);
            targetSim  = Math.min(targetSim, targetView); // keep view >= sim intact
        }

        // FEATURE: chunk-generation-safeguard - while this world is actively generating
        // terrain faster than the threshold, clamp view distance hard. Generation is the
        // one load source that can freeze the main thread outright, and it is caused by
        // exactly the players whose view distance we control.
        if (chunkGenTracker.isGenerating(world.getName())
                && config.chunkGenEmergencyViewDistance > 0 && !ws.excludeView) {
            targetView = Math.min(targetView, Math.max(config.chunkGenEmergencyViewDistance, ws.minViewDistance));
            targetSim  = Math.min(targetSim, targetView);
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
        // Given up on: something else writes this world's distances, and continuing to
        // set them against it only costs players a chunk reload every cycle. Cleared by
        // /vdt reload or by a manual distance command for this world.
        if (contestedWorlds.containsKey(world.getName())) return;

        // Apply temporary override
        if (temporaryOverrides.containsKey(world.getName())) {
            long[] ov = temporaryOverrides.get(world.getName());
            applyDistances(world, (int) ov[0], (int) ov[1], false, "temporary override active");
            return;
        }

        // FEATURE: adjustment-mode: off - lets an admin who only wants idle-pregeneration
        // or predictive pre-loading run the plugin without it ever touching sim/view
        // distance. Everything computeTarget()/checkWorld() would normally do (proactive,
        // reactive, variance-forced decreases, step clamps, emergency relief) is part of
        // that same distance-management pipeline, so it all sits behind this return rather
        // than being disabled piecemeal. preGenerator.tick() and vectorPreloader.tick() run
        // from the top of tick(), unconditionally, so they are unaffected by this.
        if (config.adjustmentMode.equals("off")) return;

        // FEATURE: per-world-mspt - judge this world by the part of the tick it is
        // responsible for rather than by the server-wide figure, so one heavy world stops
        // dragging every other world's distance down with it. Returns cachedMspt unchanged
        // when the feature is off, still warming up, or this world carries its fair share.
        double currentMspt = perWorldMspt.effectiveMspt(world, cachedMspt, cachedActiveWorlds);
        boolean varianceOverload = cachedVarianceOverload;
        double weightSum = cachedWeightSum;

        if (config.perWorldMsptLogAttribution && plugin != null && currentMspt != cachedMspt) {
            plugin.getLogger().info(String.format(
                    "%s judged at %.2fms instead of %.2fms (carries %.0f%% of the tick).",
                    world.getName(), currentMspt, cachedMspt,
                    Math.max(perWorldMspt.shareOf(world), 0.0) * 100.0));
        }

        int currentSim  = world.getSimulationDistance();
        int currentView = world.getViewDistance();

        // Same target-calculation pipeline computePlan() uses for its preview - shared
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
                applyDistances(world, preIncrease[0], preIncrease[1], true, String.format(
                        "reverted last increase (mspt=%.1f%s)", currentMspt, varianceOverload ? ", high variance" : ""));
                increaseCounters.put(key, 0);
                decreaseCounters.put(key, 0);
                revertEventCount++;
                return; // skip normal calculation this cycle, we just reverted
            }
        }

        // FIX: previously classified the whole world as "increase" or "decrease" based on
        // sim/view combined, so a mixed change (e.g. sim wants to rise while view wants to
        // fall - possible with prioritize-simulation-distance / neverReduceBelowPlayers edge
        // cases) could be misclassified as a pure decrease and skip the passed-checks-for-increase
        // confirmation delay entirely for the rising value. Any pending increase in EITHER value
        // now has to clear the confirmation delay before ANY change (including decreases) is applied.
        boolean simIncreasing  = targetSim  > currentSim;
        boolean viewIncreasing = targetView > currentView;
        boolean simDecreasing  = targetSim  < currentSim;
        boolean viewDecreasing = targetView < currentView;
        boolean anyIncrease    = simIncreasing || viewIncreasing;
        boolean anyDecrease    = simDecreasing || viewDecreasing;

        // Variance, free heap and active terrain generation each veto growth on their own.
        // Shared with the /vdt simulate preview via increaseVeto() - see there.
        if (increaseVeto(key, varianceOverload, anyIncrease, anyDecrease) != null) {
            increaseCounters.put(key, 0);
            // FIX: this returned outright, and the emergency-relief evaluation is the last
            // statement of this method - so relief could never ENGAGE while a veto was
            // standing. In proactive mode a world pinned at its minimum still computes a
            // target above it (the budget says it could afford more), which makes the cycle
            // an increase, which the memory safeguard or the chunk-generation lock then
            // vetoes. That is exactly the situation relief exists for: at the floor, still
            // overloaded, nothing left to reduce - and it was the one situation that could
            // not reach it. EmergencyRelief#releaseRecovered already covers the lifting side
            // for the same reason; engaging needed the same treatment.
            evaluateRelief(world, ws, currentMspt);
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
                applyDistances(world, applySim, applyView, true,
                        decreaseReason(ws, currentSim, currentView, currentMspt, varianceOverload));
                decreaseCounters.put(key, 0);
            }
        } else if (anyIncrease) {
            increaseCounters.merge(key, 1, Integer::sum);
            decreaseCounters.put(key, 0);
            if (increaseCounters.get(key) >= config.passedChecksForIncrease) {
                if (config.msptPredictionEnabled && wouldPredictionBlock(targetSim)) {
                    // Prediction blocks the increase - wait
                } else {
                    if (config.revertIncreaseIfOverloaded) {
                        pendingIncreaseRevert.put(key, new int[]{currentSim, currentView});
                    }
                    applyDistances(world, targetSim, targetView, true, String.format(
                            "increase (mspt=%.1f, mode=%s)", currentMspt, config.adjustmentMode));
                    increaseCounters.put(key, 0);
                }
            }
        } else {
            increaseCounters.put(key, 0);
            decreaseCounters.put(key, 0);
        }

        evaluateRelief(world, ws, currentMspt);
    }

    /**
     * FEATURE: emergency-relief - evaluated once this cycle's outcome is known.
     *
     * Only fires when there is genuinely nothing left to reduce: both values already sit at
     * their configured minimum (or are excluded) and the server is still over the threshold.
     * Shedding weather and the daylight cycle is the cheapest load left to give up before
     * the server starts dropping ticks outright.
     *
     * Reads the world's distances back rather than trusting this cycle's targets, because
     * it runs after whatever was applied - the question is where the world stands now.
     */
    private void evaluateRelief(World world, WorldSettings ws, double currentMspt) {
        boolean simAtFloor  = ws.excludeSimulation || world.getSimulationDistance() <= ws.minSimDistance;
        boolean viewAtFloor = ws.excludeView       || world.getViewDistance()       <= ws.minViewDistance;
        if (emergencyRelief.evaluate(world, simAtFloor && viewAtFloor, currentMspt)) {
            history.addLast(new HistoryEntry(System.currentTimeMillis(), world.getName(),
                    world.getSimulationDistance(), world.getSimulationDistance(),
                    world.getViewDistance(), world.getViewDistance(),
                    String.format("emergency relief engaged (mspt=%.1f, already at minimum)", currentMspt)));
            while (history.size() > HISTORY_SIZE) history.pollFirst();
        }
    }

    /**
     * Why an increase must not be applied right now, or null if nothing forbids it.
     *
     * FIX: these three vetoes lived inline in checkWorld() and only the variance one had a
     * counterpart in computePlan(). The memory safeguard and the chunk-generation lock were
     * therefore invisible to /vdt simulate, which announced an increase the engine went on
     * to refuse - on a server with a tight heap, every single cycle. computeTarget() is
     * shared precisely so the preview cannot drift from the real decision; the vetoes sit
     * one level above it and needed the same treatment. Sharing them also makes the reason
     * string the preview prints the same condition the engine acted on, rather than a
     * second wording that can fall out of step.
     *
     * Decreases are never vetoed: every one of these conditions describes a server that
     * has too much load already, so giving distance back must always stay possible. A
     * cycle that wants both (sim up, view down) counts as a decrease and passes.
     */
    private String increaseVeto(String worldName, boolean varianceOverload,
                                boolean anyIncrease, boolean anyDecrease) {
        if (!anyIncrease || anyDecrease) return null;

        // FEATURE: mspt-variance / block-increase-on-high-variance - even if the computed
        // target moved up, refuse to grow while the server is tick-unstable, regardless of
        // the passed-checks-for-increase delay.
        if (varianceOverload && config.msptVarianceBlockIncrease) {
            return "increase blocked by high MSPT variance";
        }

        // FEATURE: memory-safeguard - MSPT can look perfect right up until the heap fills
        // and the JVM spends every tick in GC, at which point MSPT reacts far too late.
        // Free heap is an independent veto on growth.
        if (isMemoryBlocking()) {
            return String.format("increase blocked by the memory safeguard (free heap %.1f%% below %.1f%%)",
                    cachedFreeMemoryPercent, config.memoryMinFreePercent);
        }

        // FEATURE: chunk-generation-safeguard / lock-increase-during-gen - growing view
        // distance while terrain is being generated feeds the exact thing that is stalling
        // the server, and produces the rubber-banding this is meant to avoid.
        if (config.chunkGenLockIncrease && chunkGenTracker.isGenerating(worldName)) {
            return "increase blocked while terrain is being generated ("
                    + chunkGenTracker.getRate(worldName) + " chunks/s)";
        }
        return null;
    }

    /**
     * Why a decrease is being applied, in terms of what actually drove it.
     *
     * FIX: this always read "decrease (mspt=X, mode=Y)", which blames tick load for every
     * reduction. A world sitting above its configured maximum - the usual case right after
     * installing, because server.properties and config.yml disagree - is brought into range
     * by the min/max clamp, not by load. The line then reported "decrease (mspt=1.9,
     * mode=reactive)" on a server idling at 1.9ms, which reads as a malfunction and sent at
     * least one admin looking for a bug that was not there. /vdt history exists to answer
     * "why is my view distance 6"; an answer that names the wrong cause is worse than none.
     */
    private String decreaseReason(WorldSettings ws, int currentSim, int currentView,
                                  double mspt, boolean varianceOverload) {
        boolean simOverMax  = !ws.excludeSimulation && currentSim  > ws.maxSimDistance;
        boolean viewOverMax = !ws.excludeView       && currentView > ws.maxViewDistance;
        if (simOverMax || viewOverMax) {
            StringBuilder over = new StringBuilder("above the configured maximum (");
            if (simOverMax)  over.append("sim ").append(currentSim).append(" > ").append(ws.maxSimDistance);
            if (simOverMax && viewOverMax) over.append(", ");
            if (viewOverMax) over.append("view ").append(currentView).append(" > ").append(ws.maxViewDistance);
            over.append(") - brought into range");
            return over.toString();
        }
        return String.format("decrease (mspt=%.1f%s, mode=%s)", mspt,
                varianceOverload ? ", high variance" : "", config.adjustmentMode);
    }

    // -------------------------------------------------------------------------
    // Per-player fixed distances (permission-based)
    // -------------------------------------------------------------------------

    // FEATURE: lets specific players (mods, streamers, etc.) keep a fixed view and/or
    // simulation distance regardless of what the plugin sets for their world. Uses
    // Paper's per-player Player#setViewDistance / Player#setSimulationDistance, which
    // only affect that individual player - they do NOT change World#getViewDistance or
    // the server-side chunk budget the rest of this plugin manages. Permission format:
    // "<permission-prefix><value>", e.g. "viewdistancetweaks.fixed.20" -> view distance 20.
    // If a player holds several such permissions, the highest value wins.

    /** True when anything actually reads the player snapshot, so an idle server skips it. */
    private boolean needsPlayerSnapshot() {
        return config.afkThrottleEnabled || config.pingThrottleEnabled
                || config.perPlayerFixedViewEnabled || config.perPlayerFixedSimEnabled
                || config.densityScalingEnabled || config.complexityWeightingEnabled
                || hasPerPlayerOverrides();
    }

    /** Re-evaluates both per-player overrides for every online player. */
    public void applyPerPlayerOverrides() {
        fixedView.applyAll();
        fixedSim.applyAll();
    }

    // FIX: World#setViewDistance (called from applyDistances()) resets EVERY player in
    // that world back to the world's own distance - including players who hold a fixed
    // permission - so their client visibly flashes to the new world distance until the
    // next scheduled sweep re-corrects it (previously up to ticks-per-check, ~30s,
    // later). Callers that change a world's distance, or that observe a player entering
    // a freshly-managed context (join, respawn, world change), call this straight away.
    public void applyPerPlayerOverrides(Player player) {
        applyPerPlayerOverrides(player, false);
    }

    // force = the server just reset this player's distances out from under us (world
    // distance changed, player joined, player switched worlds), so the values have to be
    // re-sent even when our cache still records them as applied.
    public void applyPerPlayerOverrides(Player player, boolean force) {
        fixedView.apply(player, force);
        fixedSim.apply(player, force);
    }

    /** True while at least one player is being tracked by either override. */
    public boolean hasPerPlayerOverrides() {
        return fixedView.isTracking() || fixedSim.isTracking();
    }

    /** Drops a disconnected player's tracked overrides so the maps don't grow unbounded. */
    public void forgetPlayer(UUID id) {
        // FIX: the predictive pre-loader keeps a last-known position per player to derive
        // their movement vector. Without this it kept one entry for every player who had
        // ever moved fast, for as long as the server ran.
        vectorPreloader.forget(id);
        playerSnapshot.forget(id);
        fixedView.forget(id);
        fixedSim.forget(id);
    }

    /** Snapshot for /vdt status --fixed: what we currently hold for each player. */
    public List<FixedOverrideInfo> getActiveFixedOverrides() {
        List<FixedOverrideInfo> out = new ArrayList<>();
        for (Player player : Bukkit.getOnlinePlayers()) {
            // getWorld() on a Player is a cross-region read on Folia; the snapshot already
            // carries which world each player was last seen in, gathered from their own
            // region. A player we have never sampled yet simply has nothing to report.
            String worldName = playerSnapshot.worldOf(player.getUniqueId());
            if (worldName == null) continue;
            World world = Bukkit.getWorld(worldName);
            if (world == null) continue;

            Integer view = fixedView.appliedValueIfOverridden(player);
            Integer sim  = fixedSim.appliedValueIfOverridden(player);
            if (view == null && sim == null) continue;
            out.add(new FixedOverrideInfo(
                    player.getName(),
                    worldName,
                    view, sim,
                    world.getViewDistance(),
                    world.getSimulationDistance(),
                    view == null ? null : fixedView.overrideSource(player),
                    sim  == null ? null : fixedSim.overrideSource(player)));
        }
        return out;
    }

    /** Which mechanism produced a player's override. */
    public enum OverrideSource { PERMISSION, AFK, PING }

    /** One row of /vdt status --fixed. A null value means "not overridden". */
    public record FixedOverrideInfo(String playerName, String worldName,
                                    Integer fixedView, Integer fixedSim,
                                    int worldView, int worldSim,
                                    OverrideSource viewSource, OverrideSource simSource) {}

    // Shared implementation behind both permission-driven overrides. View and
    // simulation distance need byte-for-byte the same bookkeeping - remember what we
    // applied, release players who lose the permission, survive an unsupported server
    // jar - so it lives here once instead of being duplicated per dimension.
    private final class PerPlayerOverride {

        /**
         * One value we handed a player, and why.
         *
         * FIX: only the number used to be stored, so "is this player overridden?" had to be
         * guessed by comparing it against the world's current distance. A player holding
         * viewdistancetweaks.fixed.16 in a world that happened to sit at 16 was therefore
         * reported as not overridden by /vdt status --fixed - the one command whose entire
         * job is showing what the plugin is doing. The reason is recorded now instead of
         * inferred. A null source means "not an override, this is just mirroring the
         * world's own value" - see applyNow().
         */
        private record Applied(int value, OverrideSource source) {}

        private final String label;                        // used in log output
        // Concurrent because on Folia the actual setter call - and therefore this map's
        // write - happens on each player's own region thread, not the global one.
        private final Map<UUID, Applied> applied = new ConcurrentHashMap<>();
        private volatile boolean apiUnavailable = false;

        private final BooleanSupplier         enabled;
        private final Supplier<String>        permissionPrefix;
        private final ToIntFunction<World>    worldValue;   // what to hand a released player back to
        private final ObjIntConsumer<Player>  setter;
        private final String                  apiName;
        private final IntSupplier             afkValue;     // distance to use for AFK players
        private final IntSupplier             pingValue;    // distance to use for high-ping players

        PerPlayerOverride(String label, String apiName,
                          BooleanSupplier enabled, Supplier<String> permissionPrefix,
                          ToIntFunction<World> worldValue, ObjIntConsumer<Player> setter,
                          IntSupplier afkValue, IntSupplier pingValue) {
            this.label = label;
            this.apiName = apiName;
            this.enabled = enabled;
            this.permissionPrefix = permissionPrefix;
            this.worldValue = worldValue;
            this.setter = setter;
            this.afkValue = afkValue;
            this.pingValue = pingValue;
        }

        boolean isTracking() {
            return !applied.isEmpty();
        }

        /**
         * The value we hold for this player, or null if they currently have no override.
         *
         * FIX (Folia): this used to re-derive the answer live - reading the player's
         * permissions and idle time from whichever thread ran /vdt status, which on Folia
         * is not the thread that owns them. It now reports what was actually applied and
         * is still held, which is both thread-safe and a better answer for a command whose
         * job is to show what the plugin is doing: a value we recorded is a fact, a value
         * re-resolved at display time is a second opinion that can disagree with it.
         *
         * A player we released back to their world's value keeps their entry on purpose
         * (see applyNow()), which is why the entry carries whether it is an override
         * rather than that being inferred from the number.
         */
        Integer appliedValueIfOverridden(Player player) {
            if (apiUnavailable) return null;
            Applied held = applied.get(player.getUniqueId());
            return held != null && held.source() != null ? held.value() : null;
        }

        /** Which mechanism produced this player's current override, or null if none. */
        OverrideSource overrideSource(Player player) {
            if (apiUnavailable) return null;
            Applied held = applied.get(player.getUniqueId());
            return held == null ? null : held.source();
        }

        void applyAll() {
            if (!enabled.getAsBoolean() && !config.afkThrottleEnabled && !config.pingThrottleEnabled
                    && applied.isEmpty()) return;
            for (Player player : Bukkit.getOnlinePlayers()) {
                apply(player, false);
            }
        }

        void apply(Player player, boolean force) {
            if (apiUnavailable) return;
            // FIX (Folia): everything below reads this player's own state - their effective
            // permissions, their idle time, the world they are standing in - and then writes
            // their view distance. All of it belongs to that player's region thread; only the
            // final setter call used to be dispatched there, while the decision that produced
            // it was taken on the global one. Dispatch the whole evaluation instead, so the
            // value applied is derived from state read on the thread that owns it. Inline on
            // Paper, so nothing there changes.
            scheduler.runForPlayerNow(player, () -> {
                if (player.isOnline()) applyNow(player, force);
            });
        }

        private void applyNow(Player player, boolean force) {
            UUID id = player.getUniqueId();
            int fixed = enabled.getAsBoolean() ? resolve(player) : -1;
            OverrideSource source = fixed >= MIN_DISTANCE ? OverrideSource.PERMISSION : null;

            // FEATURE: afk-player-throttling / ping-throttling - an idle player at spawn, or
            // one whose connection cannot keep up anyway, does not need the same distances as
            // someone flying an elytra, and the chunks they free up go straight back into the
            // global budget for players who are actually playing. An explicit fixed-distance
            // permission deliberately WINS over both throttles: if an admin pinned a value for
            // that player, silently overriding it would be the same class of surprise this
            // plugin exists to avoid. Throttle them by not granting the permission instead.
            //
            // If both throttles apply to the same player, the smaller (more restrictive)
            // distance wins - enabling one must never raise what the other already set.
            if (source == null) {
                boolean afk  = config.afkThrottleEnabled && afkTracker.isAfk(player);
                // Read from the snapshot rather than sampling PingTracker again here: a
                // sample mutates its debounce streak and PlayerSnapshot.refresh() already
                // took the one sample this cycle is allowed - see PingTracker's class comment.
                boolean ping = config.pingThrottleEnabled && playerSnapshot.isPingThrottled(id);

                if (afk && ping) {
                    int afkFixed = afkValue.getAsInt(), pingFixed = pingValue.getAsInt();
                    if (afkFixed <= pingFixed) { fixed = afkFixed;  source = OverrideSource.AFK;  }
                    else                       { fixed = pingFixed; source = OverrideSource.PING; }
                } else if (afk)  { fixed = afkValue.getAsInt();  source = OverrideSource.AFK;  }
                else if (ping)   { fixed = pingValue.getAsInt(); source = OverrideSource.PING; }
            }

            int desired;
            boolean isOverride = source != null;
            if (isOverride) {
                desired = fixed;
            } else if (applied.containsKey(id)) {
                // FIX: nothing ever released a player from their override. Losing the
                // permission, dropping to a lower value, or turning the feature off in
                // config + /vdt reload all left the client pinned to the old value until
                // relog. Hand them back to their world's current value - but only if WE
                // put them there. The entry deliberately stays in the map afterwards:
                // there is no API to make Paper forget a per-player override, so we keep
                // mirroring the world for the rest of the session (behaviourally identical
                // to having none, and it survives later world-distance changes).
                desired = worldValue.applyAsInt(player.getWorld());
            } else {
                return; // never overrode this player, nothing to undo
            }

            // FIX: the old code guarded with `if (player.getViewDistance() != fixed)`, but
            // Player#getViewDistance() reports the WORLD's value when no per-player override
            // is set. Whenever the world happened to already sit at the permission's value,
            // that guard read "already applied" and skipped the call - so no override was
            // ever installed and the player silently followed the world on the next change.
            // That's why the feature appeared to work for some players and not others.
            // Track what we actually applied instead of asking the server what it reports.
            Applied already = applied.get(id);
            if (!force && already != null && already.value() == desired) {
                // Same number as last time, so the client needs nothing. The reason behind
                // it can still have changed - a player who lost their permission in a world
                // that already sat at that value goes from overridden to released without
                // any value moving - and /vdt status --fixed reads exactly that flag.
                if (already.source() != source) applied.put(id, new Applied(desired, source));
                return;
            }

            setAndRecord(player, desired, id, source);
        }

        /** Highest value across all "<prefix><number>" permissions the player has, or -1. */
        int resolve(Player player) {
            // FIX: Bukkit stores permission nodes lowercased, so a permission-prefix
            // configured with any uppercase letter never matched a single node.
            String prefix = permissionPrefix.get().toLowerCase(Locale.ROOT);
            int best = -1;
            for (PermissionAttachmentInfo info : player.getEffectivePermissions()) {
                if (!info.getValue()) continue;
                String perm = info.getPermission().toLowerCase(Locale.ROOT);
                if (!perm.startsWith(prefix)) continue;
                int value = parseInt(perm.substring(prefix.length()), -1);
                // FIX: clamp instead of letting an out-of-range permission (e.g. ".64")
                // throw inside the setter and take the whole feature down via the catch.
                if (value >= MIN_DISTANCE) {
                    best = Math.max(best, Math.min(value, MAX_DISTANCE));
                }
            }
            return best;
        }

        /** Applies the value and records what was applied, and why. */
        private void setAndRecord(Player player, int value, UUID id, OverrideSource source) {
            int clamped = Math.max(MIN_DISTANCE, Math.min(MAX_DISTANCE, value));
            // Already on the player's own region thread - apply() dispatched the whole
            // evaluation there, so this must not dispatch a second time.
            try {
                setter.accept(player, clamped);
                applied.put(id, new Applied(clamped, source));
            } catch (Throwable t) {
                // FIX: this used to be an empty catch, so an unsupported server jar
                // looked exactly like a mis-configured permission - no output either way.
                apiUnavailable = true;
                applied.clear();
                plugin.getLogger().warning(label + ": " + apiName + " is not usable on this server ("
                        + t + ") - the feature is disabled for this session. Paper (or a fork) is required.");
            }
        }

        void forget(UUID id) {
            applied.remove(id);
        }
    }

    // -------------------------------------------------------------------------
    // Calculations
    // -------------------------------------------------------------------------

    /**
     * This world's share weight in the global chunk budget.
     *
     * FIX (2.7.1): complexity was multiplied in here, which had it exactly backwards.
     * myWeight decides how many chunks this world is ALLOWED, so multiplying by a 2.0x
     * cost multiplier handed an expensive world twice the chunks - roughly four times the
     * real cost - and starved the cheap world that could actually have afforded them.
     * Expensive chunks must mean FEWER of them, so the multiplier divides.
     */
    private double weightOf(World world, WorldSettings ws) {
        double base = ws.chunkWeight * (ws.priorityWorld ? 1.5 : 1.0);
        double complexity = Math.max(complexityWeigher.multiplierFor(world.getName()), 0.01);
        return base / complexity;
    }

    // FIX: chunkWeight now actually determines this world's share of the global budget,
    // instead of being computed into an unused "totalTicking" sum. weightSum is the sum
    // of (chunkWeight * priorityMultiplier) across all worlds that currently have players.
    private int calcProactiveSimDist(World world, WorldSettings ws, double weightSum) {
        if (ws.excludeSimulation) return world.getSimulationDistance();
        int inWorld = world.getPlayers().size();
        // FIX: an empty world used to be driven to its MAXIMUM. No chunks tick without
        // players so that costs nothing while it's empty, but the first player to walk in
        // lands on a fully maxed-out world and the step cap can only walk it back down one
        // notch per check - exactly the load spike startup-grace exists to avoid. Now
        // configurable via proactive-mode-settings.empty-world-target, defaulting to "min".
        if (inWorld == 0) return switch (config.emptyWorldTarget) {
            case "max"  -> ws.maxSimDistance;
            case "keep" -> world.getSimulationDistance();
            default     -> ws.minSimDistance;
        };

        double myWeight   = weightOf(world, ws);
        // This world's share of the global budget, proportional to its own weight
        int    allowedTicking = (int) (config.globalTickingChunkTarget * myWeight / weightSum);

        // (2d+1)^2 * inWorld = allowedTicking  =>  d = (sqrt(allowedTicking/inWorld) - 1) / 2
        double d = (Math.sqrt((double) allowedTicking / inWorld) - 1.0) / 2.0;
        // FEATURE: density-based-scaling - clustered players share chunks, so the flat
        // per-player assumption above under-estimates what this world can afford.
        int result = (int) Math.round(d) + clusterBonusFor(world);
        return Math.max(result, ws.minSimDistance);
    }

    private int calcProactiveViewDist(World world, WorldSettings ws, double weightSum, int simDist) {
        if (ws.excludeView) return world.getViewDistance();
        int inWorld = world.getPlayers().size();
        // See calcProactiveSimDist: empty worlds no longer default to maximum.
        // Still never below simDist, so the view >= sim invariant holds here too.
        if (inWorld == 0) return switch (config.emptyWorldTarget) {
            case "max"  -> ws.maxViewDistance;
            case "keep" -> Math.max(world.getViewDistance(), simDist);
            default     -> Math.max(ws.minViewDistance, simDist);
        };

        double myWeight          = weightOf(world, ws);
        int    allowedNonTicking = (int) (config.globalNonTickingChunkTarget * myWeight / weightSum);

        // ((2v+1)^2 - (2s+1)^2) * inWorld = allowedNonTicking
        double simSide = 2.0 * simDist + 1.0;
        double rhs     = (double) allowedNonTicking / inWorld + simSide * simSide;
        double v       = (Math.sqrt(Math.max(rhs, 0)) - 1.0) / 2.0;
        int result     = (int) Math.round(v) + clusterBonusFor(world);
        return Math.max(result, simDist);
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

    /** One recorded distance change, surfaced by /vdt history. */
    public record HistoryEntry(long timestamp, String world,
                               int oldSim, int newSim, int oldView, int newView,
                               String reason) {}

    /** Most recent change first. */
    /**
     * The (chunk count, MSPT) pairs behind the prediction, oldest first.
     *
     * Copied rather than shared: this is read from the command thread while tick() appends
     * to the live list, and handing that out would be a concurrent modification waiting to
     * happen.
     */
    public List<double[]> getMsptChunkSamples() {
        List<double[]> out = new ArrayList<>(msptChunkHistory.size());
        for (double[] sample : msptChunkHistory) out.add(new double[]{sample[0], sample[1]});
        return out;
    }

    public List<HistoryEntry> getHistory() {
        List<HistoryEntry> out = new ArrayList<>(history);
        Collections.reverse(out);
        return out;
    }

    /**
     * Notices when this plugin's own setting does not survive until the next check.
     *
     * The engine used to read each world's current distances as its starting point without
     * ever asking whether they were the values IT had left there. A second plugin writing
     * the same fields is therefore invisible: every cycle reads the foreign value as the
     * status quo, writes over it, logs an honest "20 to 12", and thirty seconds later does
     * it again. Twenty worlds of that is a flooded console, and for players it is chunks
     * unloading and reloading on a timer. Reported from a live server, where finding the
     * cause took hours because nothing in the log hinted that the plugin was being
     * overruled rather than simply doing its job.
     *
     * A single mismatch is not evidence: an admin runs a command, a world reloads, another
     * plugin does something once. {@link #CONTESTED_THRESHOLD} consecutive ones are.
     */
    private void detectContested(World world, int currentSim, int currentView) {
        String name = world.getName();
        int[] mine = lastApplied.get(name);
        if (mine == null) return;                       // nothing of ours to compare against yet
        if (mine[0] == currentSim && mine[1] == currentView) {
            contestedCounters.remove(name);             // our value held; any streak is over
            return;
        }
        if (contestedWorlds.containsKey(name)) return;  // already reported, stays reported

        if (contestedCounters.merge(name, 1, Integer::sum) < CONTESTED_THRESHOLD) return;

        contestedWorlds.put(name, new int[]{currentSim, currentView});
        contestedCounters.remove(name);
        if (plugin == null) return;                     // headless tests carry no logger

        StringBuilder what = new StringBuilder();
        if (mine[1] != currentView) {
            what.append("view distance set to ").append(mine[1])
                .append(" but found at ").append(currentView);
        }
        if (mine[0] != currentSim) {
            if (what.length() > 0) what.append(", ");
            what.append("simulation distance set to ").append(mine[0])
                .append(" but found at ").append(currentSim);
        }
        plugin.getLogger().warning("'" + name + "': " + what + " on the next check, "
                + CONTESTED_THRESHOLD + " times in a row. Something else on this server writes"
                + " these values too, so anything set here is undone within one cycle - which"
                + " makes chunks reload for players on every pass. Leaving this world alone."
                + " Use /vdt reload to resume managing it once that is sorted out.");

        namePossibleWriters();
    }

    /**
     * Follows the warning with the list of plugins that could be doing it.
     *
     * Deliberately worded as capability rather than blame: the scan reads bytecode, so it
     * finds every plugin that CAN call the setters, including ones whose feature is switched
     * off and per-player plugins that share the method name. Turning forty plugins into two
     * worth checking is the whole benefit; naming a culprit would be a guess dressed up as a
     * finding, and someone would remove an innocent plugin because of it.
     *
     * Off the main thread because it reads every jar in the folder, and once per start
     * because the answer cannot differ between worlds.
     */
    private void namePossibleWriters() {
        if (writerScanDone || scheduler == null) return;
        writerScanDone = true;
        scheduler.runAsync(() -> {
            java.io.File dir = plugin.getDataFolder().getParentFile();
            java.util.List<String> found = DistanceWriterScanner.candidates(dir);
            // removeIf, not remove: that drops only the first match, and a plugins folder
            // holding both the old and the new jar of this plugin is common enough after an
            // update. One of them would have survived into the list and had us naming
            // ourselves as a suspect.
            found.removeIf(name -> name.equals(plugin.getName()));
            if (found.isEmpty()) {
                plugin.getLogger().warning("No other plugin here appears to write view or"
                        + " simulation distance, so the source may be a server setting, a"
                        + " proxy, or a plugin that does it in a way this check cannot see."
                        + " Worth comparing the value against your server.properties.");
                return;
            }
            plugin.getLogger().warning("Plugins installed here that CAN write view or"
                    + " simulation distance: " + String.join(", ", found) + ". This lists what"
                    + " is capable of it, not what did it - a plugin whose feature is turned"
                    + " off still appears, and so does one that only changes it per player."
                    + " Check their configs for a view-distance option before changing"
                    + " anything, and do not remove a plugin on the strength of this line.");
        });
    }

    /** True while the engine has given up on a world because something else keeps overwriting it. */
    public boolean isContested(String worldName) {
        return contestedWorlds.containsKey(worldName);
    }

    /** The values that won, as {sim, view}, or null if the world is not contested. */
    public int[] contestedValues(String worldName) {
        return contestedWorlds.get(worldName);
    }

    /** Resumes management of every world the engine had given up on (reload, or an operator). */
    public void clearContested() {
        contestedWorlds.clear();
        contestedCounters.clear();
        lastApplied.clear();
    }

    /** Resumes management of one world, for a deliberate manual change to it. */
    public void clearContested(String worldName) {
        contestedWorlds.remove(worldName);
        contestedCounters.remove(worldName);
        lastApplied.remove(worldName);
    }

    public void applyDistances(World world, int simDist, int viewDist, boolean log) {
        applyDistances(world, simDist, viewDist, log, "unspecified");
    }

    public void applyDistances(World world, int simDist, int viewDist, boolean log, String reason) {
        // Last line of defence before the Bukkit setters, which throw outside [2, 32].
        // A throw here does not just fail one change: applyDistances() is called from
        // checkWorld(), which is called from tick(), so it aborts every step queued behind
        // it - override expiry, per-player overrides and all remaining world checks - for
        // as long as the offending value is in play. Callers validate and report properly;
        // this clamp exists so that a caller which forgets cannot stop the engine.
        int safeSim  = Math.max(MIN_DISTANCE, Math.min(MAX_DISTANCE, simDist));
        int safeView = Math.max(MIN_DISTANCE, Math.min(MAX_DISTANCE, viewDist));
        if (safeSim != simDist || safeView != viewDist) {
            // Guarded: a net that catches a bad value must not itself throw on the way to
            // reporting it. plugin is null in the headless tests by design.
            if (plugin != null) {
                plugin.getLogger().warning("Distance out of range for " + world.getName()
                        + " (sim=" + simDist + ", view=" + viewDist + ", allowed " + MIN_DISTANCE
                        + "-" + MAX_DISTANCE + ") - clamped to sim=" + safeSim + ", view=" + safeView
                        + ". Reason: " + reason);
            }
            simDist  = safeSim;
            viewDist = safeView;
        }

        int     oldSim  = world.getSimulationDistance();
        int     oldView = world.getViewDistance();

        // Before touching anything: is what we left here last time still here?
        detectContested(world, oldSim, oldView);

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
        if (!changed) {
            // Nothing to write, but the world still holds what we want - remember it, or
            // the next cycle has nothing to compare against and can never spot a conflict.
            lastApplied.put(world.getName(), new int[]{oldSim, oldView});
            return;
        }

        // FIX: everything below reported the REQUESTED numbers while the history entry
        // recorded the applied ones. On a world with exclude-simulation-distance the two
        // setters above are skipped, so the console line announced "Sim: 12→6" and the
        // chat format's {newSim} said 6 for a value nothing had touched - contradicting
        // /vdt history, which is the command an admin reaches for to check exactly that.
        // Read back what the world actually holds and use it everywhere.
        int appliedSim  = world.getSimulationDistance();
        int appliedView = world.getViewDistance();
        lastApplied.put(world.getName(), new int[]{appliedSim, appliedView});

        // Record before the side effects below, so /vdt history reflects exactly the
        // changes that were actually applied to the world.
        history.addLast(new HistoryEntry(System.currentTimeMillis(), world.getName(),
                oldSim, appliedSim, oldView, appliedView, reason));
        while (history.size() > HISTORY_SIZE) history.pollFirst();

        // FIX: re-apply per-player overrides right away instead of waiting for the next
        // scheduled sweep - World#setViewDistance() above just reset every player in this
        // world (including overridden ones) back to the world's new default. force=true
        // because that reset happened server-side without going through us, so our
        // cache still believes the override is in place.
        if (viewChanged || hasPerPlayerOverrides()) {
            for (Player player : world.getPlayers()) {
                applyPerPlayerOverrides(player, true);
            }
        }

        if (log && config.logChanges) {
            plugin.getLogger().info(String.format("[%s] Sim: %d→%d | View: %d→%d",
                    world.getName(), oldSim, appliedSim, oldView, appliedView));
        }
        if (config.announceChangesInChat) {
            String msg = colorize(config.announceFormat
                    .replace("{world}",   world.getName())
                    .replace("{oldSim}",  String.valueOf(oldSim))
                    .replace("{newSim}",  String.valueOf(appliedSim))
                    .replace("{oldView}", String.valueOf(oldView))
                    .replace("{newView}", String.valueOf(appliedView)));
            // FIX: only send if players are online and have permission
            Bukkit.getOnlinePlayers().stream()
                    .filter(p -> p.hasPermission("viewdistancetweaks.notify"))
                    .forEach(p -> p.sendMessage(msg));
        }
    }


    // -------------------------------------------------------------------------
    // 2.7 subsystem accessors
    // -------------------------------------------------------------------------

    public AfkTracker        afkTracker()        { return afkTracker; }
    public ChunkGenTracker   chunkGenTracker()   { return chunkGenTracker; }
    public ClusterAnalyzer   clusterAnalyzer()   { return clusterAnalyzer; }
    public EmergencyRelief   emergencyRelief()   { return emergencyRelief; }
    public PerWorldMsptTracker perWorldMspt()     { return perWorldMspt; }
    public ComplexityWeigher complexityWeigher() { return complexityWeigher; }
    public PreGenerator      preGenerator()      { return preGenerator; }
    public VectorPreloader   vectorPreloader()   { return vectorPreloader; }
    public PlayerSnapshot    playerSnapshot()    { return playerSnapshot; }

    public double getFreeMemoryPercent() { return cachedFreeMemoryPercent; }

    /** Cached cluster bonus for this world, refreshed on the global interval. */
    public int clusterBonusFor(World world) {
        if (!config.densityScalingEnabled) return 0;
        return cachedClusterBonus.getOrDefault(world.getName(), 0);
    }

    /** True while low free heap forbids any increase, regardless of MSPT. */
    public boolean isMemoryBlocking() {
        return config.memorySafeguardEnabled && cachedFreeMemoryPercent < config.memoryMinFreePercent;
    }
}
