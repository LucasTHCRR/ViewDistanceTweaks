package de.empireblocks.viewDistanceTweaks.engine;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import de.empireblocks.viewDistanceTweaks.config.VdtConfig;
import de.empireblocks.viewDistanceTweaks.util.MemoryMonitor;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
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
 *    rolling MSPT average the rest of the engine uses — not an instantaneous reading, which
 *    would produce a second, competing control loop that fights the distance logic.
 * 2. It must never be the reason a server runs out of memory. Mass generation can exhaust
 *    the heap inside a single 30-second check cycle, so this reads {@link MemoryMonitor}
 *    directly rather than the engine's cached figure, and STOPS rather than throttles —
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

    private final JavaPlugin      plugin;
    private final VdtConfig       config;
    private final MsptTracker     msptTracker;
    private final ChunkGenTracker chunkGenTracker;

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

    private String worldName = null;
    private int    centerX   = 0;   // chunk coords
    private int    centerZ   = 0;
    private int    radius    = 0;   // in chunks
    private int    index     = 0;   // position in the square spiral
    /** Incremented from the async chunk callback, so it cannot be a plain int. */
    private final AtomicInteger generated = new AtomicInteger(0);
    private int    alreadyPresent = 0; // chunks that turned out to exist already

    /** Chunk requests handed to the server that have not completed yet. */
    private final AtomicInteger inFlight = new AtomicInteger(0);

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

    public PreGenerator(JavaPlugin plugin, VdtConfig config,
                        MsptTracker msptTracker, ChunkGenTracker chunkGenTracker) {
        this.plugin = plugin;
        this.config = config;
        this.msptTracker = msptTracker;
        this.chunkGenTracker = chunkGenTracker;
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
        if (running) return "a pre-generation run is already active — stop or cancel it first";
        if (world == null) return "world not found";
        if (radiusChunks < 1) return "radius must be at least 1 chunk";
        if (radiusChunks > config.pregenMaxRadius) {
            return "radius " + radiusChunks + " exceeds the configured maximum of " + config.pregenMaxRadius;
        }

        worldName = world.getName();
        centerX   = centerChunkX;
        centerZ   = centerChunkZ;
        radius    = radiusChunks;
        index     = 0;
        generated.set(0);
        alreadyPresent = 0;
        running   = true;
        paused    = false;
        autoPaused = false;
        startedManually = manual;
        pauseReason = "";
        rateSamples.clear();
        abandonInFlight();

        save();
        plugin.getLogger().info("Pre-generation started for " + worldName + ": radius " + radius
                + " chunks around chunk " + centerX + "," + centerZ + " (" + totalChunks() + " chunks total).");
        return null;
    }

    /** Admin-requested pause. Progress is kept and stays on disk. */
    public void pause() {
        if (!running || paused) return;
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
        pauseReason = "stopped — progress kept, use /vdt pregen resume to continue";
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
        plugin.getLogger().info("Pre-generation cancelled — progress discarded.");
    }

    // -------------------------------------------------------------------------
    // Per-tick driver
    // -------------------------------------------------------------------------

    /**
     * Draws a line under the current run: anything still in flight belongs to it and must
     * not be charged to whatever comes next.
     *
     * Bumping the token is what abandons those callbacks — resetting the counter alone
     * would let them decrement past zero as they arrive. Also marks the progress file as
     * already looked for, because every caller either just wrote it or just deleted it.
     */
    private void abandonInFlight() {
        runToken.incrementAndGet();
        inFlight.set(0);
        stateProbed = true;
    }

    /** Called once per server tick from {@link DistanceEngine#tick()}. */
    public void tick() {
        // The config flag governs the AUTOMATIC trigger, not the feature as a whole. An
        // operator who typed /vdt pregen start has already made the decision, and stopping
        // their run because a config key is false would just be the plugin overruling them.
        if (!running && !config.pregenEnabled) return;

        // Work happens on an interval, not every tick: chunk generation is asynchronous and
        // submitting on every tick would just pile up requests faster than they complete.
        // FIX: the auto-start check used to sit above this, so on an empty server with no
        // active run it read the progress file off disk on EVERY tick — twenty file reads
        // per second, forever.
        if (++tickCounter < Math.max(config.pregenTickInterval, 1)) return;
        tickCounter = 0;

        if (!running) {
            if (config.pregenEnabled && config.pregenAutoStart) maybeAutoStart();
            if (!running) return;
        }

        String blocker = currentBlocker();
        if (blocker != null) {
            if (!paused || !autoPaused || !blocker.equals(pauseReason)) {
                paused = true;
                autoPaused = true;
                pauseReason = blocker;
                chunkGenTracker.clearPreGenClaims();
            }
            return;
        }

        // Nothing is blocking. Release an automatic pause; an operator pause stays put.
        if (paused && autoPaused) {
            paused = false;
            autoPaused = false;
            pauseReason = "";
        }
        if (paused) return;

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
        // pass, so it gets its own, far larger allowance.
        int scanBudget = Math.max(generateBudget, 1) * SCAN_BUDGET_FACTOR;

        for (int scanned = 0; scanned < scanBudget && generateBudget > 0; scanned++) {
            if (index >= totalChunks()) {
                finish();
                return;
            }
            int[] offset = ComplexityWeigher.spiralOffset(index++);
            int cx = centerX + offset[0];
            int cz = centerZ + offset[1];

            // A chunk that already exists costs a disk read, not a generation pass. Skipping
            // it keeps a resumed run from re-walking ground it already covered.
            if (world.isChunkGenerated(cx, cz)) {
                alreadyPresent++;
                continue;
            }

            chunkGenTracker.claimForPreGen(worldName, cx, cz);
            inFlight.incrementAndGet();
            requestChunk(world, cx, cz);
            generateBudget--;
        }
        // FIX: this used to write the progress file after every batch — several times a
        // second, for a run lasting hours. The file only has to be recent enough that a
        // crash costs seconds of work, not accurate to the individual chunk.
        saveThrottled();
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
        final int token = runToken.get();
        try {
            java.util.concurrent.CompletableFuture<?> future =
                    world.getChunkAtAsync(cx, cz, true);
            future.whenComplete((chunk, error) -> {
                // The run this chunk belonged to is over — its counters are not ours to touch.
                if (runToken.get() != token) return;
                inFlight.decrementAndGet();
                if (error != null) {
                    plugin.getLogger().warning("Pre-generation failed for chunk " + cx + "," + cz + ": " + error);
                    return;
                }
                generated.incrementAndGet();
            });
        } catch (Throwable t) {
            if (runToken.get() == token) inFlight.decrementAndGet();
            // FIX: this used to call cancel(), which deletes the progress file outright, so a
            // single refused chunk request threw away an entire run — hours of generation on a
            // large radius — and the log line blamed the server jar whatever the real cause
            // was. Folia is the likely trigger: getChunkAtAsync can refuse a call issued from
            // the global region scheduler, which is where this runs. stop() keeps the progress
            // and leaves the run resumable once the cause is understood; the operator pause it
            // sets is not lifted automatically, so nothing retries the failure in a loop.
            boolean apiMissing = t instanceof NoSuchMethodError || t instanceof UnsupportedOperationException;
            plugin.getLogger().warning(apiMissing
                    ? "Pre-generation needs Paper's async chunk API (" + t.getClass().getSimpleName()
                      + ") — run stopped, progress kept."
                    : "Pre-generation could not request chunk " + cx + "," + cz + " (" + t
                      + ") — run stopped, progress kept. Use /vdt pregen resume to continue.");
            stop();
        }
    }

    /**
     * Records where the run stands, so the rate reflects real progress.
     *
     * Generated chunks are sampled alongside processed ones because the two cost wildly
     * different amounts and a single blended figure is worse than useless — see
     * {@link #etaSeconds()}.
     */
    private synchronized void sampleRate() {
        rateSamples.addLast(new long[]{System.currentTimeMillis(), processedCount(), generated.get()});
        while (rateSamples.size() > RATE_WINDOW) rateSamples.pollFirst();
    }

    private void finish() {
        plugin.getLogger().info("Pre-generation for " + worldName + " complete: "
                + generated.get() + " chunks generated, " + alreadyPresent + " already existed.");
        running = false;
        paused = false;
        chunkGenTracker.clearPreGenClaims();
        abandonInFlight();
        deleteState();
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
    public int     alreadyPresentCount() { return alreadyPresent; }
    public int     centerChunkX() { return centerX; }
    public int     centerChunkZ() { return centerZ; }

    /** Total chunks in the square this run covers. */
    public int totalChunks() {
        int side = 2 * radius + 1;
        return side * side;
    }

    public int processedCount() { return Math.min(index, totalChunks()); }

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

    /** Chunks actually generated per second — the figure that decides when a run finishes. */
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
     * chunks/s while genuinely generating at 11 — an estimate off by a factor of a hundred,
     * for a run that had hours left. An estimate nobody can trust is worse than none,
     * because people act on it.
     *
     * Generation rate is the right divisor. The spiral walks outward from the centre, and
     * the terrain that already exists is the explored area around spawn — contiguous and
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
        o.addProperty("index", index);
        o.addProperty("generated", generated.get());
        o.addProperty("alreadyPresent", alreadyPresent);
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

            // FIX: the file was trusted as written. A radius past the configured maximum —
            // an old file kept after the limit was lowered, or one edited by hand — resumed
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
            alreadyPresent = o.has("alreadyPresent") ? o.get("alreadyPresent").getAsInt() : 0;
            paused    = o.has("paused") && o.get("paused").getAsBoolean();
            startedManually = o.has("manual") && o.get("manual").getAsBoolean();
            autoPaused = false;
            pauseReason = paused ? "paused before the last restart" : "";
            running   = true;
            rateSamples.clear();
            return true;
        } catch (Exception e) {
            plugin.getLogger().warning("Could not read " + STATE_FILE + " (" + e.getMessage()
                    + ") — starting without a resumed run.");
            return false;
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
