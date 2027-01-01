package com.synsenetwork.vanadium;

import com.synsenetwork.vanadium.generation.GenerationTurns;
import com.synsenetwork.vanadium.light.LightSolvers;
import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.publication.Publications;
import com.synsenetwork.vanadium.publication.Publisher;
import com.synsenetwork.vanadium.runtime.CpuBudget;
import com.synsenetwork.vanadium.runtime.NumaPlacement;
import com.synsenetwork.vanadium.runtime.RunPolicy;
import com.synsenetwork.vanadium.runtime.TurnFailure;
import com.synsenetwork.vanadium.runtime.TurnWatchdog;
import com.synsenetwork.vanadium.runtime.ZgcCheck;
import com.synsenetwork.vanadium.turn.TurnClock;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.world.WorldSimulations;
import net.minecraft.CrashReport;
import net.minecraft.ReportType;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerTickRateManager;
import net.minecraft.util.Util;
import org.jspecify.annotations.Nullable;

import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;

/**
 * What Vanadium keeps for one running server: its published state and the workers that give its owners their turns.
 * Created before the levels load, and gone once the server has stopped. {@link VanadiumMod} has the order of events.
 *
 * <p>The server thread starts and stops it and hands on {@code /tick}. It gives out no turns and waits for none until
 * the end.
 */
public final class VanadiumServer {
    /** Owners at a time. Chosen, not measured. */
    private static final int OWNER_CAPACITY = 1 << 16;

    /** What one plan can change and depend on. Chosen, not measured. */
    private static final int MAX_CHANGES = 128;
    private static final int MAX_KEYS = 1024;

    /** Written by the server thread, read by any. */
    private static volatile @Nullable VanadiumServer instance;

    private final MinecraftServer server;
    private final Publications publications;
    private final Publisher hostPublisher;
    private final TurnClock clock;
    private final RunPolicy policy;
    /** Null if the system chooses where the workers run. */
    private final @Nullable NumaPlacement placement;
    private final TurnPool turns;
    private final GenerationTurns generation;
    private final LightSolvers lightSolvers;
    private final TurnWatchdog watchdog;
    private final WorldSimulations worlds = new WorldSimulations(this);

    /** The first turn that failed, or null. Written by its worker; the log has the others. */
    private final AtomicReference<@Nullable TurnFailure> failure = new AtomicReference<>();

    /** The rest is the server thread's. */
    private boolean failureReported;
    private boolean turnsStopped;
    private boolean steppingOrSprinting;

    private VanadiumServer(MinecraftServer server) {
        CpuBudget budget = CpuBudget.detect();
        VanadiumMod.LOGGER.info("Will use {}", budget.describe());
        ZgcCheck.warnIfNotZgc(ZgcCheck.collectors(), VanadiumMod.LOGGER::warn);

        this.server = server;
        this.publications = new Publications(budget.workers() + 1, MAX_CHANGES, MAX_KEYS);
        this.hostPublisher = this.publications.publisher(budget.workers());
        this.clock = new TurnClock(0, server.tickRateManager().nanosecondsPerTick());
        this.policy = new RunPolicy(this.publications, this.hostPublisher, this.clock);
        this.lightSolvers = new LightSolvers(budget.workers());

        this.placement = NumaPlacement.detectIfRequested(budget.workers());
        if (this.placement == null) {
            this.turns = new TurnPool(budget.workers(), OWNER_CAPACITY, budget.backgroundWorkers(), this::fail);
        } else {
            this.turns = TurnPool.placed(this.placement, OWNER_CAPACITY, budget.backgroundWorkers(), this::fail);
            VanadiumMod.LOGGER.info("Each worker is tied to one CPU. {}", this.placement.describe());
        }
        try {
            this.generation = new GenerationTurns(this.turns, budget.backgroundWorkers());
            this.watchdog = new TurnWatchdog(this.turns::runningTurns, VanadiumMod.LOGGER::warn);
        } catch (Throwable failure) {
            // Until this object is the instance, nobody else can end the pool's threads.
            this.turns.close();
            throw failure;
        }
    }

    /** The running server's, or null while none runs. Any thread. */
    public static @Nullable VanadiumServer instance() {
        return instance;
    }

    /** Before the server creates its levels. */
    static void start(MinecraftServer server) {
        // One is left when a server failed while it stopped.
        stop();
        VanadiumServer created = new VanadiumServer(server);
        instance = created;
        created.watchdog.start();
    }

    /** Once the server has stopped. */
    static void stop() {
        VanadiumServer stopped = instance;
        if (stopped == null) {
            return;
        }

        try {
            stopped.stopTurns();
        } finally {
            instance = null;
        }
    }

    public MinecraftServer server() {
        return this.server;
    }

    public Publications publications() {
        return this.publications;
    }

    /**
     * The server thread's publisher, which has the index after the workers'. A turn uses the one of its worker.
     *
     * @throws IllegalStateException on another thread
     */
    public Publisher hostPublisher() {
        if (!this.server.isSameThread()) {
            throw new IllegalStateException("only the server thread uses its publisher, not "
                    + Thread.currentThread().getName());
        }
        return this.hostPublisher;
    }

    public TurnPool turns() {
        return this.turns;
    }

    /** Where the workers run, or null if the system chooses. Any thread. */
    public @Nullable NumaPlacement placement() {
        return this.placement;
    }

    public GenerationTurns generation() {
        return this.generation;
    }

    public LightSolvers lightSolvers() {
        return this.lightSolvers;
    }

    public TurnClock clock() {
        return this.clock;
    }

    public WorldSimulations worlds() {
        return this.worlds;
    }

    /** The empty dedicated server only services its connections. Its next real tick sets the policy again. */
    public void pauseWhenEmpty() {
        this.policy.sync(this.turns, true, this.server.tickRateManager().nanosecondsPerTick());
    }

    /**
     * Makes the plan depend on the turns being let go: it can't be published any more once they are frozen, get another
     * rate or end. Returns false if they don't run now. Then the turn does nothing and asks for no other, because every
     * owner gets a signal when they go on.
     *
     * <p>Ask this before {@link #clock}, whose slot then belongs to the same policy or the plan fails. Not for what
     * {@code /tick freeze} exempts: players and what carries them. Any thread.
     */
    public boolean requireRunning(Plan plan) {
        return this.policy.require(plan) && this.failure.get() == null;
    }

    /** Hands on what {@code /tick} has changed. A server that pauses because it is empty doesn't get here. */
    void syncPolicy() {
        ServerTickRateManager rate = this.server.tickRateManager();
        boolean steppingOrSprinting = rate.isSteppingForward() || rate.isSprinting();
        if (steppingOrSprinting && !this.steppingOrSprinting) {
            VanadiumMod.LOGGER.warn("/tick step and /tick sprint only work for what Minecraft itself ticks. What "
                    + "Vanadium simulates stays frozen during a step, and keeps its rate during a sprint");
        }
        this.steppingOrSprinting = steppingOrSprinting;
        this.policy.sync(this.turns, rate.isFrozen(), rate.nanosecondsPerTick());
    }

    /**
     * Ends the turns and waits for those that run, before anything is saved. The watchdog says which one it waits for.
     * Calling it again does nothing.
     */
    void stopTurns() {
        if (this.turnsStopped) {
            return;
        }
        this.turnsStopped = true;

        try {
            // First, because a turn that is stuck may keep the server from getting any further.
            this.reportFailure();
            this.policy.stop();
        } catch (IllegalStateException e) {
            // After a publication that failed halfway. The end of the pool keeps the turns from publishing as well.
            VanadiumMod.LOGGER.error("The turns could not be told that the server stops", e);
        } finally {
            try (this.watchdog; this.turns) {
                this.generation.close();
                long handedOver = 0;
                long refused = 0;
                for (GenerationTurns.Step step : GenerationTurns.Step.values()) {
                    GenerationTurns.Progress progress = this.generation.progress(step);
                    handedOver += progress.handedOver();
                    refused += progress.refused();
                }
                VanadiumMod.LOGGER.info("Minecraft finishes chunk generation during shutdown. "
                        + "{} waiting jobs have been handed over", handedOver);
                if (refused > 0) {
                    VanadiumMod.LOGGER.error("Minecraft refused {} waiting jobs of the chunk generation. "
                            + "Their chunks stay unfinished", refused);
                }
            }
        }
        this.reportFailure();
    }

    /** What a turn threw, on its worker. The server stops, because what the owner had to do will not happen. */
    private void fail(TurnHandle handle, Throwable thrown) {
        TurnFailure failed = TurnFailure.of(handle, this.clock.slot(), thrown);
        this.failure.compareAndSet(null, failed);
        this.server.halt(false);
        VanadiumMod.LOGGER.error("The server stops: {}", failed.describe(), thrown);
    }

    /** Writes the crash report of the first turn that failed, once. */
    private void reportFailure() {
        TurnFailure failed = this.failure.get();
        if (failed == null || this.failureReported) {
            return;
        }
        this.failureReported = true;

        CrashReport report = CrashReport.forThrowable(failed.thrown(), "A turn of Vanadium failed");
        report.addCategory("Failed turn")
                .setDetail("Owner", failed.owner())
                .setDetail("Worker", failed.worker())
                .setDetail("Newest slot of the clock", failed.slot());
        this.server.fillSystemReport(report.getSystemReport());

        Path file = this.server.getServerDirectory().resolve("crash-reports")
                .resolve("crash-" + Util.getFilenameFormattedDateTime() + "-vanadium.txt");
        if (report.saveToFile(file, ReportType.CRASH)) {
            VanadiumMod.LOGGER.error("The server stops because {}. The crash report is in {}",
                    failed.describe(), file.toAbsolutePath());
        } else {
            VanadiumMod.LOGGER.error("The server stops because {}. The crash report could not be saved",
                    failed.describe(), failed.thrown());
        }
    }
}
