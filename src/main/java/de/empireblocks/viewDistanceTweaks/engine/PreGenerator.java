package de.empireblocks.viewDistanceTweaks.engine;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import de.empireblocks.viewDistanceTweaks.config.VdtConfig;
import de.empireblocks.viewDistanceTweaks.util.MemoryMonitor;
import de.empireblocks.viewDistanceTweaks.util.SchedulerAdapter;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.WorldBorder;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Generates terrain ahead of time, so players never have to wait for it.
 *
 * Chunk generation is the single most expensive thing a Minecraft server does, and the one
 * the rest of this plugin can only ever react to. Pre-generating removes the cause instead:
 * terrain that already exists is read from disk, which is cheap, and the chunk-generation
 * safeguard never has to trip in the first place.
 *
 * Doing it safely is the whole problem, and the design follows from three constraints:
 *
 * 1. It must never be the reason a server lags. Generation is throttled against the same
 *    rolling MSPT average the rest of the engine uses - not an instantaneous reading, which
 *    would produce a second, competing control loop that fights the distance logic.
 * 2. It must never be the reason a server runs out of memory. Mass generation can exhaust
 *    the heap inside a single 30-second check cycle, so this reads {@link MemoryMonitor}
 *    directly rather than the engine's cached figure, and STOPS rather than throttles -
 *    a slower path to an OutOfMemoryError is still an OutOfMemoryError.
 * 3. It must survive a restart. Progress is written to disk, so a run that is interrupted
 *    by a crash or a nightly reboot resumes exactly where it stopped instead of silently
 *    losing hours of work.
 *
 * It also claims its own chunks with {@link ChunkGenTracker} so the plugin does not mistake
 * its own pre-generation for players outrunning the generator and clamp their view distance.
 */
public final class PreGenerator {

    /** Progress file, kept in the plugin's data folder next to config.yml. */
    private static final String STATE_FILE = "pregen.json";

    /**
     * Records the area an AUTOMATIC run has finished, so it is not immediately built again.
     *
     * FIX: finish() deleted the progress file and left nothing behind saying the work was
     * done, while abandonInFlight() set stateProbed, so maybeAutoStart() skipped loadState()
     * and simply called start() again on the same spawn centre and radius. An idle server
     * therefore re-walked the whole area forever - 251,001 chunks per lap at the default
     * radius of 250, each probe pulling its chunk into the heap. The marker is compared
     * against the area the config currently asks for, so raising the radius or pointing the
     * feature at another world still starts a run; only repeating finished work is stopped.
     */
    private static final String DONE_FILE = "pregen-done.json";

    /** How many completed chunks to remember for the rolling rate shown by /vdt pregen status. */
    private static final int RATE_WINDOW = 64;

    /** Minimum gap between progress writes. */
    private static final long SAVE_INTERVAL_MS = 5_000L;

    /**
     * How many chunk positions may be examined for each one that may be generated.
     * Checking whether a chunk exists is orders of magnitude cheaper than building it,
     * so a run crossing already-built terrain should not be paced by the generator.
     */
    private static final int SCAN_BUDGET_FACTOR = 64;

    /** Passed for a chunk request that is not part of the spiral's progress tracking. */
    private static final int NO_INDEX = -1;

    private final JavaPlugin      plugin;
    private final VdtConfig       config;
    private final MsptTracker     msptTracker;
    private final ChunkGenTracker chunkGenTracker;
    private final SchedulerAdapter scheduler;

    // --- run state -------------------------------------------------------------
    private boolean running = false;
    private boolean paused  = false;
    /** True when the pause came from the engine (players online, MSPT, memory), not from an admin. */
    private boolean autoPaused = false;
    /**
     * True when an operator started this run with /vdt pregen rather than the zero-player
     * trigger. Such a run keeps going with players online: someone who typed the command
     * while standing in the world is not asking to be told to log off first. MSPT and
     * memory throttling still apply, so it still cannot hurt the server.
     */
    private boolean startedManually = false;
    private String  pauseReason = "";

    /**
     * A future start armed by /vdt pregen schedule: fires at a clock time rather than
     * waiting for the server to empty, then re-arms itself for the same time the next day.
     * Session-only, like every other command-set runtime state in this plugin - not written
     * to config.yml, so it needs re-arming after a restart. Package-visible for tests.
     */
    record ScheduledStart(String worldName, int radius, long fireAtEpochMilli) {
        ScheduledStart nextDay() {
            return new ScheduledStart(worldName, radius, fireAtEpochMilli + 24L * 60 * 60 * 1000);
        }
    }
    private ScheduledStart scheduledStart = null;

    private String worldName = null;
    private int    centerX   = 0;   // chunk coords
    private int    centerZ   = 0;
    private int    radius    = 0;   // in chunks
    private int    index     = 0;   // position in the square spiral
    /** Incremented from the async chunk callback, so it cannot be a plain int. */
    private final AtomicInteger generated = new AtomicInteger(0);
    /**
     * Chunks that turned out to exist already.
     *
     * FIX: this was a plain int while `generated` right above it is an AtomicInteger for
     * exactly the stated reason - both are now incremented from the asynchronous chunk
     * callback, on Folia from several region threads at once. Increments were being lost
     * and the main thread could read a stale value into /vdt pregen status and the state file.
     */
    private final AtomicInteger alreadyPresent = new AtomicInteger(0);

    /** Chunk requests handed to the server that have not completed yet. */
    private final AtomicInteger inFlight = new AtomicInteger(0);

    /** Existence probes outstanding - cheap next to a generation, so they get their own cap. */
    private final AtomicInteger probesInFlight = new AtomicInteger(0);

    /**
     * Spiral positions a probe found missing while the generation budget was full. Bounded
     * by the probe window, and drained in order at the top of every batch so the run still
     * walks outwards. Positions rather than coordinates, because spiralOffset() turns one
     * into the other deterministically and the position is what progress is measured in.
     */
    private final java.util.concurrent.ConcurrentLinkedDeque<Integer> pendingGeneration =
            new java.util.concurrent.ConcurrentLinkedDeque<>();

    /**
     * Every spiral position this run has started and not yet finished - probed but not
     * answered, answered but not yet generated, or generating right now.
     *
     * FIX: progress used to be derived by subtracting the *count* of outstanding work from
     * the probe frontier. That is only correct if the unfinished chunks are the most
     * recently probed ones, and probes complete out of order, so they are not: with
     * position 5 still waiting and the frontier at 100, the saved resume point was 99 and
     * chunk 5 was never built. A sorted set of the actual positions answers the question
     * the state file needs - the lowest position that is not finished - instead of
     * approximating it. It also covers chunks that have left the pending queue and are
     * mid-generation, which the old arithmetic counted as done before they existed.
     */
    private final java.util.concurrent.ConcurrentSkipListSet<Integer> unresolved =
            new java.util.concurrent.ConcurrentSkipListSet<>();

    /**
     * Identifies the current run, so a chunk that completes after its run ended is ignored.
     *
     * FIX: nothing reset {@link #inFlight}, and the async callback incremented the counters
     * unconditionally. Chunks still in flight when a run was cancelled or finished therefore
     * landed on whatever run came next: its "generated" total counted terrain it had not
     * built, and its first batches were charged for requests belonging to a run that no
     * longer existed. Bumping the token abandons those callbacks instead.
     */
    private final AtomicInteger runToken = new AtomicInteger(0);

    /**
     * Whether the progress file has been looked for since the last run ended.
     *
     * FIX: the automatic trigger called loadState() on every pass, so an idle server with
     * pre-generation enabled asked the filesystem whether progress existed several times a
     * second, forever, to be told "no" each time.
     */
    private boolean stateProbed = false;

    /**
     * The area a completed automatic run covered, or null if none is on record.
     *
     * Deliberately NOT reset by abandonInFlight() the way stateProbed is: that method draws
     * a line under one run, while this outlives every run and is only replaced when another
     * automatic one finishes.
     */
    private String completedSignature = null;

    /** Whether {@link #DONE_FILE} has been read yet this session. */
    private boolean completedProbed = false;

    /**
     * Rolling {timestampMs, processedCount} samples behind the rate and ETA.
     *
     * FIX: this used to record only completed GENERATIONS, so a run skipping over terrain
     * that already existed reported "0.0 chunks/s, ETA unknown" while the progress counter
     * visibly climbed. What decides when a run finishes is chunks processed, generated or
     * not, so that is what gets measured.
     */
    private final Deque<long[]> rateSamples = new ArrayDeque<>();

    private int tickCounter = 0;

    /** Millisecond timestamp of the last progress write, to keep saves off the hot path. */
    private long lastSaveAt = 0L;

    public PreGenerator(JavaPlugin plugin, VdtConfig config, MsptTracker msptTracker,
                        ChunkGenTracker chunkGenTracker, SchedulerAdapter scheduler) {
        this.plugin = plugin;
        this.config = config;
        this.msptTracker = msptTracker;
        this.chunkGenTracker = chunkGenTracker;
        this.scheduler = scheduler;
    }

    // -------------------------------------------------------------------------
    // Lifecycle
    // -------------------------------------------------------------------------

    /**
     * Starts a run. Any previous progress for a different area is replaced.
     *
     * @return null on success, or a human-readable reason why it could not start
     */
    public String start(World world, int centerChunkX, int centerChunkZ, int radiusChunks) {
        return start(world, centerChunkX, centerChunkZ, radiusChunks, true);
    }

    public String start(World world, int centerChunkX, int centerChunkZ, int radiusChunks, boolean manual) {
        if (running) return "a pre-generation run is already active - stop or cancel it first";
        if (world == null) return "world not found";
        if (radiusChunks < 1) return "radius must be at least 1 chunk";
        if (radiusChunks > config.pregenMaxRadius) {
            return "radius " + radiusChunks + " exceeds the configured maximum of " + config.pregenMaxRadius;
        }

        // FEATURE: respect-world-border - a radius reaching past the border would only
        // generate chunks nobody inside it can ever reach. Clamped rather than refused: the
        // caller asked for terrain around a point, and the biggest area actually usable there
        // is the closest honest answer to that, not an error.
        int effectiveRadius = radiusChunks;
        if (config.pregenRespectWorldBorder) {
            int borderCap = maxRadiusWithinBorder(world, centerChunkX, centerChunkZ);
            if (borderCap < 1) {
                return "the world border leaves no room to pre-generate around chunk "
                        + centerChunkX + "," + centerChunkZ;
            }
            effectiveRadius = Math.min(radiusChunks, borderCap);
        }

        worldName = world.getName();
        centerX   = centerChunkX;
        centerZ   = centerChunkZ;
        radius    = effectiveRadius;
        index     = 0;
        generated.set(0);
        alreadyPresent.set(0);
        running   = true;
        paused    = false;
        autoPaused = false;
        startedManually = manual;
        pauseReason = "";
        rateSamples.clear();
        abandonInFlight();

        save();
        String clampNote = effectiveRadius < radiusChunks
                ? " (clamped from " + radiusChunks + " by the world border)" : "";
        plugin.getLogger().info("Pre-generation started for " + worldName + ": radius " + radius
                + clampNote + " chunks around chunk " + centerX + "," + centerZ
                + " (" + totalChunks() + " chunks total).");
        return null;
    }

    /**
     * How far a square pre-generation area may extend from this centre before it would reach
     * outside the world border, in chunks. Never negative.
     *
     * The border is itself a square, not a circle, so this is a straight chunk-space distance
     * check on each axis rather than anything trigonometric. Floors instead of rounding, so a
     * run this feeds can never claim a chunk even partly outside the border.
     */
    private static int maxRadiusWithinBorder(World world, int centerChunkX, int centerChunkZ) {
        WorldBorder border = world.getWorldBorder();
        int halfSizeChunks = (int) Math.floor(border.getSize() / 2.0 / 16.0);
        Location center = border.getCenter();
        int borderCenterChunkX = (int) Math.floor(center.getX() / 16.0);
        int borderCenterChunkZ = (int) Math.floor(center.getZ() / 16.0);

        int fromX = halfSizeChunks - Math.abs(centerChunkX - borderCenterChunkX);
        int fromZ = halfSizeChunks - Math.abs(centerChunkZ - borderCenterChunkZ);
        return Math.max(Math.min(fromX, fromZ), 0);
    }

    // -------------------------------------------------------------------------
    // Fixed-time scheduling
    // -------------------------------------------------------------------------

    /**
     * Arms a daily start at the next occurrence of this time of day, in the server's local
     * time zone. Replaces whatever was armed before.
     *
     * Fires even with players online - the empty-server gate start-when-empty uses does not
     * apply to this trigger - but the run itself still answers to pause-above-mspt,
     * min-free-memory-percent and pause-when-players-online once it is going, exactly like
     * any other automatic run. Only the START condition changes.
     */
    public void scheduleStart(String worldName, int radius, LocalTime timeOfDay) {
        scheduledStart = new ScheduledStart(worldName, radius, nextFireTime(timeOfDay, Clock.systemDefaultZone()));
    }

    public void cancelScheduledStart() {
        scheduledStart = null;
    }

    public boolean hasScheduledStart()      { return scheduledStart != null; }
    public String  scheduledWorldName()     { return scheduledStart == null ? null : scheduledStart.worldName(); }
    public int     scheduledRadius()        { return scheduledStart == null ? -1   : scheduledStart.radius(); }
    public long    scheduledFireAtEpochMilli() { return scheduledStart == null ? -1L : scheduledStart.fireAtEpochMilli(); }

    /** The next epoch millisecond this time of day occurs at - today if still ahead, else tomorrow. */
    static long nextFireTime(LocalTime timeOfDay, Clock clock) {
        ZonedDateTime now = ZonedDateTime.now(clock);
        ZonedDateTime candidate = now.with(timeOfDay).withNano(0);
        if (!candidate.isAfter(now)) candidate = candidate.plusDays(1);
        return candidate.toInstant().toEpochMilli();
    }

    /**
     * Starts a run whose time has come, unless the generator is already busy - then this
     * occurrence is skipped and the schedule re-arms for tomorrow, rather than firing hours
     * late the moment the generator frees up.
     */
    private void maybeScheduledStart() {
        if (scheduledStart == null || System.currentTimeMillis() < scheduledStart.fireAtEpochMilli()) return;

        // Re-arming is wrapped around the whole attempt, not just appended after it: if
        // starting throws for any reason, this is a daily trigger driven from tick() with
        // nothing above it to catch a failure - letting one escape would take the periodic
        // check down with it, and re-arming AFTER a throw would never run at all, wedging
        // today's failure in place forever instead of just trying again tomorrow.
        try {
            if (!running) {
                World world = Bukkit.getWorld(scheduledStart.worldName());
                if (world == null) {
                    plugin.getLogger().warning("Scheduled pre-generation for '" + scheduledStart.worldName()
                            + "' could not start - that world is not loaded.");
                } else {
                    int spawnChunkX = world.getSpawnLocation().getBlockX() >> 4;
                    int spawnChunkZ = world.getSpawnLocation().getBlockZ() >> 4;
                    // A failure here (e.g. the world border leaves no room) is worth a line
                    // in the console: silently re-arming for tomorrow would otherwise fail
                    // the same way forever with nothing anywhere to say so.
                    String error = start(world, spawnChunkX, spawnChunkZ, scheduledStart.radius(), false);
                    if (error != null) {
                        plugin.getLogger().warning("Scheduled pre-generation for '" + scheduledStart.worldName()
                                + "' could not start: " + error);
                    }
                }
            }
        } catch (Throwable t) {
            plugin.getLogger().warning("Scheduled pre-generation for '" + scheduledStart.worldName()
                    + "' failed to start: " + t);
        } finally {
            scheduledStart = scheduledStart.nextDay();
        }
    }

    /**
     * Admin-requested pause. Progress is kept and stays on disk.
     *
     * FIX: this returned early on `paused`, which also covers an AUTOMATIC pause - the
     * engine's own hold for players online, high MSPT or a tight heap. So /vdt pregen pause
     * during one of those did nothing at all while the command reported "paused", and the
     * moment the blocker cleared, tick() lifted its own pause and the run carried on. Only
     * a pause an operator already set is worth refusing; an automatic one is exactly what
     * this command has to be able to take over, which is what stop() has always done.
     */
    public void pause() {
        if (!running) return;
        if (paused && !autoPaused) return;
        paused = true;
        autoPaused = false;
        pauseReason = "paused by an operator";
        chunkGenTracker.clearPreGenClaims();
        save();
    }

    /**
     * Resumes an admin-paused run.
     *
     * @return false if there was nothing to resume, so the caller can say so instead of
     *         reporting success twice in a row
     */
    public boolean resume() {
        if (!running || !paused) return false;
        paused = false;
        autoPaused = false;
        pauseReason = "";
        save();
        return true;
    }

    /** Stops the run but keeps the progress file, so it can be started again later. */
    public void stop() {
        if (!running) return;
        paused = true;
        autoPaused = false;
        pauseReason = "stopped - progress kept, use /vdt pregen resume to continue";
        chunkGenTracker.clearPreGenClaims();
        save();
        plugin.getLogger().info("Pre-generation stopped at " + generated.get() + "/" + totalChunks() + " chunks. Progress kept.");
    }

    /** Abandons the run and deletes the progress file. Irreversible. */
    public void cancel() {
        running = false;
        paused = false;
        autoPaused = false;
        pauseReason = "";
        chunkGenTracker.clearPreGenClaims();
        rateSamples.clear();
        abandonInFlight();
        deleteState();
        plugin.getLogger().info("Pre-generation cancelled - progress discarded.");
    }

    // -------------------------------------------------------------------------
    // Per-tick driver
    // -------------------------------------------------------------------------

    /**
     * Draws a line under the current run: anything still in flight belongs to it and must
     * not be charged to whatever comes next.
     *
     * Bumping the token is what abandons those callbacks - resetting the counter alone
     * would let them decrement past zero as they arrive. Also marks the progress file as
     * already looked for, because every caller either just wrote it or just deleted it.
     */
    private void abandonInFlight() {
        runToken.incrementAndGet();
        inFlight.set(0);
        probesInFlight.set(0);
        pendingGeneration.clear();
        unresolved.clear();
        stateProbed = true;
    }

    /** Called once per server tick from {@link DistanceEngine#tick()}. */
    public void tick() {
        // The config flag governs the AUTOMATIC trigger, not the feature as a whole. An
        // operator who typed /vdt pregen start has already made the decision, and stopping
        // their run because a config key is false would just be the plugin overruling them.
        // The same reasoning covers a run a /vdt pregen schedule armed: an operator already
        // said what they wanted, so an armed schedule keeps this method live too.
        if (!running && !config.pregenEnabled && scheduledStart == null) return;

        // Work happens on an interval, not every tick: chunk generation is asynchronous and
        // submitting on every tick would just pile up requests faster than they complete.
        // FIX: the auto-start check used to sit above this, so on an empty server with no
        // active run it read the progress file off disk on EVERY tick - twenty file reads
        // per second, forever.
        if (++tickCounter < Math.max(config.pregenTickInterval, 1)) return;
        tickCounter = 0;

        if (!running) {
            if (config.pregenEnabled && config.pregenAutoStart) maybeAutoStart();
            if (!running) maybeScheduledStart();
            if (!running) return;
        }

        // An operator pause is an instruction, not a hold that lifts once conditions improve,
        // so nothing below may touch it.
        //
        // FIX: this check did not exist, and the blocker branch below set autoPaused = true
        // whatever kind of pause was already standing. A run an operator had paused or
        // stopped was therefore relabelled as an automatic pause by the next blocker to come
        // along - a player logging in, an MSPT spike, a dip in free heap - and the release
        // below then lifted it the moment that blocker cleared. /vdt pregen pause and
        // /vdt pregen stop both reported success and were undone minutes later, and the
        // pause reason an admin saw in /vdt pregen status was the blocker rather than their
        // own command. handleRequestFailure() is the worse case: it calls stop() precisely
        // so a refused chunk request is not retried, on the stated grounds that "the operator
        // pause it sets is not lifted automatically" - which was not true, so the run came
        // back and requested the same failing chunk again.
        if (paused && !autoPaused) return;

        String blocker = currentBlocker();
        if (blocker != null) {
            if (!paused || !blocker.equals(pauseReason)) {
                paused = true;
                autoPaused = true;
                pauseReason = blocker;
                chunkGenTracker.clearPreGenClaims();
            }
            return;
        }

        // Nothing is blocking, and an operator pause returned above - so any pause still
        // standing here is one this method set itself.
        if (paused) {
            paused = false;
            autoPaused = false;
            pauseReason = "";
        }

        submitBatch();
        sampleRate();
    }

    /**
     * Why generation cannot run right now, or null if it may.
     *
     * Ordered by severity: memory first, because it is the only one where continuing risks
     * taking the whole server down rather than merely making it slower.
     */
    private String currentBlocker() {
        // Read live rather than the engine's cached value: that one refreshes once per
        // ticks-per-check (30s by default), and a mass-generation run can exhaust the heap
        // well inside that window.
        if (config.memorySafeguardEnabled) {
            double free = MemoryMonitor.freePercent();
            if (free < config.pregenMinFreeMemoryPercent) {
                return String.format("free heap %.1f%% is below the %.1f%% pre-generation floor",
                        free, config.pregenMinFreeMemoryPercent);
            }
        }

        World world = Bukkit.getWorld(worldName);
        if (world == null) return "world '" + worldName + "' is not loaded";

        // Only automatic runs step aside for players. A manual run was asked for
        // explicitly and stays throttled by MSPT and memory instead.
        if (!startedManually && config.pregenPauseWithPlayers && !Bukkit.getOnlinePlayers().isEmpty()) {
            return "players are online";
        }

        // The same rolling average the distance engine uses, so the two never disagree about
        // whether the server is busy.
        double mspt = msptTracker.getAverageMspt();
        if (mspt > config.pregenPauseAboveMspt) {
            return String.format("server is busy (MSPT %.1f above the %.1f pre-generation limit)",
                    mspt, config.pregenPauseAboveMspt);
        }
        return null;
    }

    /** Hands the next few chunks to the server, respecting the concurrency cap. */
    private void submitBatch() {
        World world = Bukkit.getWorld(worldName);
        if (world == null) return;

        int generateBudget = config.pregenChunksPerBatch - inFlight.get();
        if (generateBudget <= 0) return;

        // FIX: skipping used to consume the generation budget, so a run walking through
        // terrain that already exists advanced at the same few chunks per batch as one
        // building new terrain. Resuming a large run near spawn crawled for hours over
        // ground it had nothing to do on. Existence is a cheap lookup next to a generation
        // pass, so it gets its own, far larger allowance - computed as probeBudget below.

        // FIX (Folia): the existence check used to be world.isChunkGenerated(cx, cz), a
        // synchronous call that blocks inside CraftWorld on a CompletableFuture. On Folia
        // that parked the global region thread on a future only that thread could have
        // completed - the server stopped ticking entirely, the watchdog reported the
        // global region missing for 30 seconds and it never came back. With
        // idle-pregeneration's default start-when-empty, that fired on its own the moment
        // the last player logged off.
        //
        // The probe below asks the same question without blocking anyone:
        // getChunkAtAsync(x, z, false) completes with the chunk when it exists and with
        // null when it would have to be generated, and it generates nothing either way.
        // Existing chunks are therefore still skipped far faster than they are built -
        // the property that keeps a resumed run from crawling over explored ground - but
        // the answer now arrives in a callback instead of on the calling thread.
        // Probing is allowed to run ahead of generation - that is what keeps a resumed run
        // from crawling over explored ground - but only by a bounded window. Without a cap
        // the spiral is walked to its end within seconds while the backlog of chunks still
        // to build grows to the size of the whole run: progress then reports 100% with
        // thousands of chunks outstanding, and a restart at that point loses every one of
        // them, because the saved position is the probe frontier rather than the work done.
        int window = Math.max(config.pregenChunksPerBatch, 1) * SCAN_BUDGET_FACTOR;
        int probeBudget = Math.min(
                Math.max(generateBudget, 1) * SCAN_BUDGET_FACTOR - probesInFlight.get(),
                window - pendingGeneration.size() - probesInFlight.get());

        // Chunks a probe already found missing, waiting for a generation slot. Draining
        // these first keeps the spiral in order and bounds how far probing runs ahead.
        while (generateBudget > 0 && !pendingGeneration.isEmpty()) {
            beginGeneration(world, pendingGeneration.pollFirst());
            generateBudget--;
        }

        for (int probed = 0; probed < probeBudget; probed++) {
            if (index >= totalChunks()) {
                finishWhenDrained();
                return;
            }
            probe(world, index++);
        }
        // FIX: this used to write the progress file after every batch - several times a
        // second, for a run lasting hours. The file only has to be recent enough that a
        // crash costs seconds of work, not accurate to the individual chunk.
        saveThrottled();
    }

    /**
     * Asks whether one chunk already exists, without blocking and without generating it.
     *
     * Runs on the region that owns the chunk (inline on Paper) because that is the only
     * thread allowed to answer the question on Folia.
     */
    private void probe(World world, int idx) {
        final int token = runToken.get();
        final int cx = centerX + ComplexityWeigher.spiralOffset(idx)[0];
        final int cz = centerZ + ComplexityWeigher.spiralOffset(idx)[1];
        unresolved.add(idx);
        probesInFlight.incrementAndGet();
        scheduler.runForChunk(world, cx, cz, () -> {
            // FIX: the counter used to be decremented on this path too, but abandonInFlight()
            // has already zeroed it by the time a stale callback arrives, so every one of
            // them drove it negative - which then widened the probe window of the run that
            // came after. Guarded the way inFlight always was.
            if (runToken.get() != token) return;
            try {
                world.getChunkAtAsync(cx, cz, false).whenComplete((chunk, error) -> {
                    if (runToken.get() != token) return;
                    probesInFlight.decrementAndGet();
                    if (error != null || chunk == null) {
                        // An unanswerable probe counts as "needs generating" rather than
                        // silently skipping ground the run is responsible for.
                        pendingGeneration.addLast(idx);
                        return;
                    }
                    alreadyPresent.incrementAndGet();   // existed already, nothing to build
                    unresolved.remove(idx);
                });
            } catch (Throwable t) {
                probesInFlight.decrementAndGet();
                unresolved.remove(idx);
                handleRequestFailure(t, cx, cz);
            }
        });
    }

    /** Claims a chunk for pre-generation and asks for it to be built. */
    private void beginGeneration(World world, int idx) {
        int cx = centerX + ComplexityWeigher.spiralOffset(idx)[0];
        int cz = centerZ + ComplexityWeigher.spiralOffset(idx)[1];
        chunkGenTracker.claimForPreGen(worldName, cx, cz);
        inFlight.incrementAndGet();
        requestChunk(world, cx, cz, idx);
    }

    /**
     * The spiral has been walked to the end, but probes and generations may still be out.
     * Finishing early would report a total before the last chunks were built, so the run
     * only ends once nothing is outstanding.
     */
    private void finishWhenDrained() {
        if (probesInFlight.get() > 0 || inFlight.get() > 0
                || !pendingGeneration.isEmpty() || !unresolved.isEmpty()) return;
        finish();
    }

    private void saveThrottled() {
        long now = System.currentTimeMillis();
        if (now - lastSaveAt < SAVE_INTERVAL_MS) return;
        lastSaveAt = now;
        save();
    }

    /**
     * Asks the server for one chunk, generating it if needed.
     *
     * Calls Paper's async chunk API directly. A server jar without it raises a linkage error
     * on the first request rather than at load time, which the catch below turns into a
     * stopped run instead of a broken plugin.
     */
    private void requestChunk(World world, int cx, int cz) {
        requestChunk(world, cx, cz, NO_INDEX);
    }

    /**
     * @param idx the chunk's spiral position, released once it is built, or {@link #NO_INDEX}
     *            when the caller is not tracking progress for it
     */
    private void requestChunk(World world, int cx, int cz, int idx) {
        // Same reasoning as probe(): the chunk belongs to a region, and on Folia only that
        // region's thread may ask for it. Inline on Paper.
        //
        // FIX: the token used to be read inside requestChunkNow(), i.e. after the hop to the
        // region thread. On Paper runForChunk is inline and the two are the same instant, so
        // the guard held; on Folia a run that was cancelled or finished in between left the
        // task reading the token of the run that came NEXT. Its callback then decremented
        // that run's inFlight (past zero, widening its batch budget), counted a chunk it had
        // not built, and released an index from its `unresolved` set - which is exactly what
        // resolvedIndex() and therefore the saved resume point are derived from, so the new
        // run skipped ground it never generated. probe() has always captured at dispatch;
        // this path has to do the same.
        final int token = runToken.get();
        scheduler.runForChunk(world, cx, cz, () -> requestChunkNow(world, cx, cz, idx, token));
    }

    private void requestChunkNow(World world, int cx, int cz, int idx, int token) {
        // The run ended between the dispatch above and this task reaching its region. Its
        // counters were reset by abandonInFlight(), so there is nothing to decrement and no
        // reason to build a chunk for a run that no longer exists.
        if (runToken.get() != token) return;
        try {
            java.util.concurrent.CompletableFuture<?> future =
                    world.getChunkAtAsync(cx, cz, true);
            future.whenComplete((chunk, error) -> {
                // The run this chunk belonged to is over - its counters are not ours to touch.
                if (runToken.get() != token) return;
                inFlight.decrementAndGet();
                // Released either way: a chunk that could not be built is not going to be
                // built by leaving it outstanding, and holding it would stall both the
                // resume point and the end of the run behind a chunk nobody retries.
                release(idx);
                if (error != null) {
                    plugin.getLogger().warning("Pre-generation failed for chunk " + cx + "," + cz + ": " + error);
                    return;
                }
                generated.incrementAndGet();
            });
        } catch (Throwable t) {
            if (runToken.get() == token) {
                inFlight.decrementAndGet();
                release(idx);
            }
            handleRequestFailure(t, cx, cz);
        }
    }

    private void release(int idx) {
        if (idx != NO_INDEX) unresolved.remove(idx);
    }

    /**
     * A chunk request was refused. Shared by the probe and the generation path.
     *
     * FIX: this used to call cancel(), which deletes the progress file outright, so a single
     * refused request threw away an entire run - hours of generation on a large radius - and
     * the log line blamed the server jar whatever the real cause was. stop() keeps the
     * progress and leaves the run resumable once the cause is understood; the operator pause
     * it sets is not lifted automatically, so nothing retries the failure in a loop.
     */
    private void handleRequestFailure(Throwable t, int cx, int cz) {
        boolean apiMissing = t instanceof NoSuchMethodError || t instanceof UnsupportedOperationException;
        plugin.getLogger().warning(apiMissing
                ? "Pre-generation needs Paper's async chunk API (" + t.getClass().getSimpleName()
                  + ") - run stopped, progress kept."
                : "Pre-generation could not request chunk " + cx + "," + cz + " (" + t
                  + ") - run stopped, progress kept. Use /vdt pregen resume to continue.");
        stop();
    }

    /**
     * Records where the run stands, so the rate reflects real progress.
     *
     * Generated chunks are sampled alongside processed ones because the two cost wildly
     * different amounts and a single blended figure is worse than useless - see
     * {@link #etaSeconds()}.
     */
    private synchronized void sampleRate() {
        rateSamples.addLast(new long[]{System.currentTimeMillis(), processedCount(), generated.get()});
        while (rateSamples.size() > RATE_WINDOW) rateSamples.pollFirst();
    }

    private void finish() {
        plugin.getLogger().info("Pre-generation for " + worldName + " complete: "
                + generated.get() + " chunks generated, " + alreadyPresent.get() + " already existed.");
        running = false;
        paused = false;
        chunkGenTracker.clearPreGenClaims();
        // Remembered before abandonInFlight() clears the run's parameters is not a concern -
        // it does not touch them - but the marker has to be written before the progress file
        // is deleted, or a crash in between would leave nothing on record at all.
        // Only automatic runs: a manual one was asked for explicitly and is not something
        // the zero-player trigger would have started, so it says nothing about that area.
        if (!startedManually) {
            completedSignature = signature(worldName, centerX, centerZ, radius);
            saveCompleted();
        }
        abandonInFlight();
        deleteState();
    }

    /** Identifies one area of work, so a finished run can be told apart from a different one. */
    private static String signature(String world, int cx, int cz, int radius) {
        return world + ":" + cx + ":" + cz + ":" + radius;
    }

    /** Starts a run automatically once the server empties, if one is configured. */
    private void maybeAutoStart() {
        if (!Bukkit.getOnlinePlayers().isEmpty()) return;
        if (config.pregenAutoWorld == null || config.pregenAutoWorld.isBlank()) return;

        World world = Bukkit.getWorld(config.pregenAutoWorld);
        if (world == null) return;

        // Resume an interrupted run rather than starting a fresh one over the same ground.
        // Looked for once: nothing outside this class writes the file, so asking the
        // filesystem again on every pass only produces the same answer at four stats a
        // second for as long as the server stays empty.
        if (!stateProbed) {
            stateProbed = true;
            if (loadState()) {
                plugin.getLogger().info("Resuming interrupted pre-generation for " + worldName
                        + " at " + generated.get() + "/" + totalChunks() + " chunks.");
                return;
            }
        }
        int spawnChunkX = world.getSpawnLocation().getBlockX() >> 4;
        int spawnChunkZ = world.getSpawnLocation().getBlockZ() >> 4;

        // Work this trigger has already completed is not started again. See DONE_FILE.
        if (!completedProbed) {
            completedProbed = true;
            loadCompleted();
        }
        String wanted = signature(world.getName(), spawnChunkX, spawnChunkZ, config.pregenAutoRadius);
        if (wanted.equals(completedSignature)) return;

        start(world, spawnChunkX, spawnChunkZ, config.pregenAutoRadius, false);
    }

    // -------------------------------------------------------------------------
    // Status
    // -------------------------------------------------------------------------

    public boolean isRunning() { return running; }
    public boolean isManual()  { return startedManually; }
    public boolean isPaused()  { return paused; }
    public String  pauseReason() { return pauseReason; }
    public String  world()     { return worldName; }
    public int     radius()    { return radius; }
    public int     generatedCount()      { return generated.get(); }
    public int     alreadyPresentCount() { return alreadyPresent.get(); }
    public int     centerChunkX() { return centerX; }
    public int     centerChunkZ() { return centerZ; }

    /** Total chunks in the square this run covers. */
    public int totalChunks() {
        int side = 2 * radius + 1;
        return side * side;
    }

    /**
     * How many chunks this run has actually dealt with.
     *
     * NOT the probe frontier: a chunk that has only been asked about, or that is waiting
     * for a generation slot, is not done. Reporting the frontier made a run announce 100%
     * while thousands of chunks were still queued behind it, and an ETA computed from that
     * is worse than none - the same reason etaSeconds() divides by the generation rate.
     */
    public int processedCount() { return Math.min(resolvedIndex(), totalChunks()); }

    /**
     * The position everything below is finished at.
     *
     * FIX: this used to subtract the *number* of outstanding chunks from the probe
     * frontier, which only lands in the right place if the unfinished ones are the most
     * recently probed. Probes complete out of order, so a chunk left waiting at position 5
     * while the frontier stood at 100 produced a resume point of 99 and was never built.
     * The lowest position actually outstanding is the honest answer, and it also holds
     * back for chunks that are mid-generation rather than counting them as done.
     */
    private int resolvedIndex() {
        Integer lowest = unresolved.isEmpty() ? null : unresolved.first();
        return lowest == null ? index : Math.min(lowest, index);
    }

    public double percentComplete() {
        int total = totalChunks();
        return total == 0 ? 100.0 : Math.min(100.0, processedCount() * 100.0 / total);
    }

    /**
     * Chunks per second overall, averaged over the window rather than sampled instantly.
     *
     * An instantaneous figure is useless here: throttling makes the real rate swing between
     * zero and the batch size from one tick to the next, and a number that jumps around
     * cannot be used to judge how long a run will take.
     *
     * This mixes two operations that differ by two orders of magnitude, so it says how fast
     * the run is moving right now and nothing about how long it will take. Use
     * {@link #generationRate()} for that.
     */
    public synchronized double chunksPerSecond() {
        return rateOver(1);
    }

    /** Chunks actually generated per second - the figure that decides when a run finishes. */
    public synchronized double generationRate() {
        return rateOver(2);
    }

    /** Chunks per second that turned out to exist already and were skipped. */
    public synchronized double skipRate() {
        return Math.max(chunksPerSecond() - generationRate(), 0.0);
    }

    /** Rate of change of one sampled column across the whole window. */
    private double rateOver(int column) {
        if (rateSamples.size() < 2) return 0.0;
        long[] oldest = rateSamples.peekFirst();
        long[] newest = rateSamples.peekLast();
        long spanMs = newest[0] - oldest[0];
        long done   = newest[column] - oldest[column];
        if (spanMs <= 0 || done <= 0) return 0.0;
        return done * 1000.0 / spanMs;
    }

    /**
     * Seconds remaining, or -1 when that cannot honestly be answered yet.
     *
     * FIX: this used to divide the remaining chunks by the blended rate, which made the
     * number swing by two orders of magnitude depending on which phase the window happened
     * to cover. A resumed run crossing already-built terrain reported "2m 20s" at 1000
     * chunks/s while genuinely generating at 11 - an estimate off by a factor of a hundred,
     * for a run that had hours left. An estimate nobody can trust is worse than none,
     * because people act on it.
     *
     * Generation rate is the right divisor. The spiral walks outward from the centre, and
     * the terrain that already exists is the explored area around spawn - contiguous and
     * near the middle. So once the run starts generating, it has left the explored region
     * and what remains is overwhelmingly new. While it is still only skipping there is no
     * generation rate to divide by, and the honest answer is that it is not known yet.
     */
    public long etaSeconds() {
        double rate = generationRate();
        if (rate <= 0.0) return -1;
        int remaining = totalChunks() - processedCount();
        return (long) (remaining / rate);
    }

    // -------------------------------------------------------------------------
    // Persistence
    // -------------------------------------------------------------------------

    private Path statePath() {
        return plugin.getDataFolder().toPath().resolve(STATE_FILE);
    }

    /**
     * Writes progress to disk.
     *
     * The start parameters are stored alongside the position on purpose: after a restart
     * /vdt pregen status can then report the full picture without an admin having to
     * remember which command they originally ran.
     */
    private void save() {
        if (!running) return;
        JsonObject o = new JsonObject();
        o.addProperty("world", worldName);
        o.addProperty("centerX", centerX);
        o.addProperty("centerZ", centerZ);
        o.addProperty("radius", radius);
        // The conservative position, for the reason given on resolvedIndex(): a crash must
        // not be able to skip chunks that were queued but never built.
        o.addProperty("index", resolvedIndex());
        o.addProperty("generated", generated.get());
        o.addProperty("alreadyPresent", alreadyPresent.get());
        o.addProperty("paused", paused && !autoPaused);
        o.addProperty("manual", startedManually);
        try {
            Files.createDirectories(statePath().getParent());
            Files.writeString(statePath(), o.toString(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            plugin.getLogger().warning("Could not save pre-generation progress: " + e.getMessage());
        }
    }

    /**
     * Restores an interrupted run from disk.
     *
     * @return true if a run was restored
     */
    public boolean loadState() {
        Path path = statePath();
        if (!Files.isRegularFile(path)) return false;
        try {
            JsonObject o = JsonParser.parseString(Files.readString(path, StandardCharsets.UTF_8)).getAsJsonObject();
            worldName = o.get("world").getAsString();
            centerX   = o.get("centerX").getAsInt();
            centerZ   = o.get("centerZ").getAsInt();
            radius    = o.get("radius").getAsInt();
            index     = o.get("index").getAsInt();

            // FIX: the file was trusted as written. A radius past the configured maximum -
            // an old file kept after the limit was lowered, or one edited by hand - resumed
            // a run that start() would have refused outright, and a radius of zero or less
            // made totalChunks() nonsense. The same bounds apply however a run begins.
            if (radius < 1 || radius > config.pregenMaxRadius) {
                plugin.getLogger().warning("Ignoring " + STATE_FILE + ": radius " + radius
                        + " is outside the allowed range 1-" + config.pregenMaxRadius
                        + ". Start a new run with /vdt pregen start.");
                running = false;
                return false;
            }
            if (index < 0) index = 0;
            generated.set(o.has("generated") ? o.get("generated").getAsInt() : 0);
            alreadyPresent.set(o.has("alreadyPresent") ? o.get("alreadyPresent").getAsInt() : 0);
            paused    = o.has("paused") && o.get("paused").getAsBoolean();
            startedManually = o.has("manual") && o.get("manual").getAsBoolean();
            autoPaused = false;
            pauseReason = paused ? "paused before the last restart" : "";
            running   = true;
            rateSamples.clear();
            pendingGeneration.clear();
            unresolved.clear();
            return true;
        } catch (Exception e) {
            plugin.getLogger().warning("Could not read " + STATE_FILE + " (" + e.getMessage()
                    + ") - starting without a resumed run.");
            return false;
        }
    }

    private Path donePath() {
        return plugin.getDataFolder().toPath().resolve(DONE_FILE);
    }

    /** Records the area the automatic trigger has just finished, so it is not rebuilt. */
    private void saveCompleted() {
        JsonObject o = new JsonObject();
        o.addProperty("world", worldName);
        o.addProperty("centerX", centerX);
        o.addProperty("centerZ", centerZ);
        o.addProperty("radius", radius);
        try {
            Files.createDirectories(donePath().getParent());
            Files.writeString(donePath(), o.toString(), StandardCharsets.UTF_8);
            plugin.getLogger().info("Idle pre-generation will not repeat this area. Raise "
                    + "idle-pregeneration.radius, or delete " + DONE_FILE + " from the plugin "
                    + "folder, to have it run again.");
        } catch (IOException e) {
            // Not fatal: the marker is only there to stop repeated work, and the in-memory
            // copy already does that for the rest of this session.
            plugin.getLogger().warning("Could not record completed pre-generation: " + e.getMessage());
        }
    }

    /** Reads the completed-area marker, once per session. Absent or unreadable means "none". */
    private void loadCompleted() {
        Path path = donePath();
        if (!Files.isRegularFile(path)) return;
        try {
            JsonObject o = JsonParser.parseString(Files.readString(path, StandardCharsets.UTF_8)).getAsJsonObject();
            completedSignature = signature(o.get("world").getAsString(),
                    o.get("centerX").getAsInt(), o.get("centerZ").getAsInt(), o.get("radius").getAsInt());
        } catch (Exception e) {
            plugin.getLogger().warning("Could not read " + DONE_FILE + " (" + e.getMessage()
                    + ") - idle pre-generation will treat the area as unfinished.");
        }
    }

    private void deleteState() {
        try {
            Files.deleteIfExists(statePath());
        } catch (IOException e) {
            plugin.getLogger().warning("Could not delete " + STATE_FILE + ": " + e.getMessage());
        }
    }

    /** Called on plugin disable so an in-progress run is not lost. */
    public void shutdown() {
        if (running) {
            chunkGenTracker.clearPreGenClaims();
            save();
            plugin.getLogger().info("Pre-generation progress saved at " + processedCount()
                    + "/" + totalChunks() + " chunks.");
        }
    }
}
