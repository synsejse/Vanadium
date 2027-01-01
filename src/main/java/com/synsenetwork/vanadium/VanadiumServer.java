package com.synsenetwork.vanadium;

import com.synsenetwork.vanadium.chunk.Arrivals;
import com.synsenetwork.vanadium.concurrent.Interactions;
import com.synsenetwork.vanadium.concurrent.PerThreadRandValue;
import com.synsenetwork.vanadium.config.DeveloperProperties;
import com.synsenetwork.vanadium.config.VanadiumConfig;
import com.synsenetwork.vanadium.config.WorkerCount;
import com.synsenetwork.vanadium.diagnostics.ServerTickEvent;
import com.synsenetwork.vanadium.diagnostics.TickBenchmark;
import com.synsenetwork.vanadium.diagnostics.TickProfiler;
import com.synsenetwork.vanadium.diagnostics.WaveDiagnostics;
import com.synsenetwork.vanadium.io.AsyncPlayerIo;
import com.synsenetwork.vanadium.locate.AsyncLocate;
import com.synsenetwork.vanadium.network.PlayerInput;
import com.synsenetwork.vanadium.stage.Frame;
import com.synsenetwork.vanadium.tick.IdleWorkers;
import com.synsenetwork.vanadium.tick.ServerSpin;
import com.synsenetwork.vanadium.tick.SpareTime;
import com.synsenetwork.vanadium.tick.TickScheduler;
import com.synsenetwork.vanadium.tick.WorkerPool;
import com.synsenetwork.vanadium.tracking.TrackingStage;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.Util;
import org.jspecify.annotations.Nullable;

/**
 * What Vanadium keeps for one running server: created before its levels load and closed once it has stopped. An
 * integrated server opens one world after another in the same JVM, and each gets a new one.
 *
 * <p>Mixins reach it through {@link #instance()}. Without a server there is none, and vanilla does what it always did.
 */
public final class VanadiumServer {
    /** Written by the server thread, read by any. */
    private static volatile @Nullable VanadiumServer instance;

    private final MinecraftServer server;
    private final WorkerPool pool;
    private final Interactions interactions;
    private final WaveDiagnostics diagnostics = new WaveDiagnostics(Vanadium.LOGGER::warn);
    private final TickScheduler scheduler;
    private final Frame frame;
    private final TrackingStage tracking;
    private final SpareTime spareTime = new SpareTime();
    private final ServerSpin serverSpin = new ServerSpin();
    private final Arrivals arrivals;
    private final PlayerInput playerInput;
    private final AsyncLocate asyncLocate;
    private final AsyncPlayerIo asyncPlayerIo;
    private final TickProfiler profiler;
    private final TickBenchmark benchmark;

    /** The running tick's, null between ticks. */
    private @Nullable ServerTickEvent tickEvent;

    private VanadiumServer(MinecraftServer server) {
        // Before any thread starts: a mistyped experiment fails the launch instead of measuring `auto`.
        Integer spawnParticipants = DeveloperProperties.participantLimit(TickScheduler.SPAWN_PARTICIPANTS_PROPERTY);

        VanadiumConfig config = Vanadium.config();
        int workers = WorkerCount.resolve(config.workers);
        if (config.workers <= 0) {
            Vanadium.LOGGER.info("Will use {} threads, isolation {} chunks ({})",
                    workers, config.isolation, WorkerCount.describeAuto());
        } else {
            Vanadium.LOGGER.info("Will use {} threads, isolation {} chunks", workers, config.isolation);
        }
        if (spawnParticipants != null) {
            Vanadium.LOGGER.warn("Experimental: natural spawn attempts use at most {} of {} threads (-D{})",
                    spawnParticipants, workers + 1, TickScheduler.SPAWN_PARTICIPANTS_PROPERTY);
        }
        ZgcCheck.warnIfNotZgc(ZgcCheck.collectors(), Vanadium.LOGGER::warn);

        this.server = server;
        this.pool = new WorkerPool(workers);
        this.interactions = new Interactions(this.pool);
        this.scheduler = new TickScheduler(this.pool, this.interactions, config.isolation, spawnParticipants);
        this.scheduler.setDiagnostics(this.diagnostics);
        this.frame = new Frame(server, this.scheduler, this.interactions);
        this.tracking = new TrackingStage(server, this.scheduler);
        this.arrivals = new Arrivals(server, this.spareTime);
        this.playerInput = new PlayerInput(server);
        this.asyncLocate = new AsyncLocate(server, server::isStopped, workers);
        this.asyncPlayerIo = new AsyncPlayerIo(server);
        this.profiler = new TickProfiler(this.scheduler);
        this.benchmark = new TickBenchmark(server, this.scheduler);
        PerThreadRandValue.setServerThread(Thread.currentThread());
    }

    /** The running server's, or null while none runs. Any thread. */
    public static @Nullable VanadiumServer instance() {
        return instance;
    }

    /** Before the server creates its levels. */
    static void start(MinecraftServer server) {
        // One is left when a server failed while it stopped.
        stop();
        instance = new VanadiumServer(server);
    }

    /** Once the server has stopped. */
    static void stop() {
        VanadiumServer stopped = instance;
        if (stopped == null) {
            return;
        }

        try {
            stopped.close();
        } finally {
            // Not before: whoever saves a file meanwhile has to wait for what is queued of it.
            instance = null;
        }
    }

    public Interactions interactions() {
        return this.interactions;
    }

    public TickScheduler scheduler() {
        return this.scheduler;
    }

    public Frame frame() {
        return this.frame;
    }

    public TrackingStage tracking() {
        return this.tracking;
    }

    public SpareTime spareTime() {
        return this.spareTime;
    }

    public ServerSpin serverSpin() {
        return this.serverSpin;
    }

    public Arrivals arrivals() {
        return this.arrivals;
    }

    public PlayerInput playerInput() {
        return this.playerInput;
    }

    public AsyncLocate asyncLocate() {
        return this.asyncLocate;
    }

    public AsyncPlayerIo asyncPlayerIo() {
        return this.asyncPlayerIo;
    }

    public TickProfiler profiler() {
        return this.profiler;
    }

    public TickBenchmark benchmark() {
        return this.benchmark;
    }

    /** What the pool's idle workers do: the config's mode, from the next tick on; for live checks. */
    public IdleWorkers idleWorkers() {
        return this.pool.idleWorkers();
    }

    void beginTick() {
        this.tickEvent = new ServerTickEvent();
        this.tickEvent.begin();

        VanadiumConfig config = Vanadium.config();
        config.refreshSerialRules();
        this.pool.configureIdle(config.idleWorkersMode());
        this.pool.tickStarted();
        this.profiler.beginTick();
        this.diagnostics.setThreshold(config.slowWaveMillis);
        this.diagnostics.setDetailed(config.detailedTickDiagnostics);
    }

    void endTick() {
        // How long the server will sleep before the next tick decides whether idle workers park now, and when they are
        // woken again.
        long nextTick = this.server.getNextTickTime();
        this.pool.tickEnded(nextTick - Util.getNanos(), this.server.tickRateManager().isSprinting());
        this.serverSpin.arm(nextTick, this.pool.serverSpinNanos());

        if (this.tickEvent != null) {
            this.tickEvent.commit();
            this.tickEvent = null;
        }
        this.benchmark.endTick();
        this.profiler.endTick();
    }

    /** The server is about to stop: nothing may ask for chunks any more. */
    void stopBackgroundWork() {
        this.asyncLocate.stop();
        this.spareTime.stop();
    }

    private void close() {
        // Again, for a server that never said that it is about to stop.
        this.asyncLocate.stop();
        this.asyncPlayerIo.close();
        PerThreadRandValue.setServerThread(null);
        this.diagnostics.close();
        this.pool.close();
    }
}
