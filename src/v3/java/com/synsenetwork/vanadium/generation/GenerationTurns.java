package com.synsenetwork.vanadium.generation;

import com.synsenetwork.vanadium.turn.Turn;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import org.jspecify.annotations.Nullable;

import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;

/**
 * Runs Minecraft's own code for the structure starts, the biomes and the terrain of new chunks in
 * {@link TurnPriority#BACKGROUND} turns, so that exploration shares the workers with the simulation instead of
 * competing with it from Minecraft's threads. What a job computes, what it depends on and who hears of its result stay
 * Minecraft's.
 *
 * <p>A few owners, the lanes, take the jobs in the order of their arrival, one per turn. So no more than that many run
 * at a time. The queue has no limit of its own, because a job can't be refused without losing its chunk: it holds one
 * job at most for each chunk that Minecraft is generating, whose tickets limit those.
 *
 * <p>Runs from the start of the server on, also while the clock is frozen. One per server, which
 * {@linkplain #close closes} it before the pool. Any thread.
 */
public final class GenerationTurns implements AutoCloseable {
    /** What Minecraft generates here. */
    public enum Step {
        STRUCTURES,
        BIOMES,
        TERRAIN
    }

    /**
     * The jobs of one step since the start. Each ends up as either finished or handed over.
     *
     * @param submitted  all that Minecraft asked for
     * @param finished   those that ran in a turn, with what depended directly on them, also if they failed
     * @param handedOver those that Minecraft's executor got, because this was closed
     */
    public record Progress(long submitted, long finished, long handedOver) {
        /** Those that wait or run in a turn. */
        public long outstanding() {
            return this.submitted - this.finished - this.handedOver;
        }
    }

    private static final class Counts {
        private final LongAdder submitted = new LongAdder();
        private final LongAdder finished = new LongAdder();
        private final LongAdder handedOver = new LongAdder();
    }

    /** @param minecraft where Minecraft would have run it */
    private record Job(Step step, Runnable command, Executor minecraft) {
        /** The boundary with the vanilla kernel and its future's continuations. */
        private void runKernel() {
            this.command.run();
        }
    }

    /** An owner that takes the next job in each of its turns. */
    private final class Lane implements Turn {
        private final TurnHandle handle;

        /** Whether it needs a signal to look at the queue again. Who changes it to false gives that signal. */
        private final AtomicBoolean idle = new AtomicBoolean(true);

        /** For reports. */
        private volatile @Nullable Step running;

        private Lane(TurnPool pool, int home) {
            TurnHandle admitted = pool.admit(TurnPriority.BACKGROUND, home, this);
            if (admitted == null) {
                throw new IllegalStateException("the pool has no place for the generation of terrain");
            }
            this.handle = admitted;
        }

        @Override
        public void run(TurnHandle handle, int worker) {
            // Not every signal is for a job. A lane that has one must not look idle, or the next job would wait for it.
            this.idle.set(false);
            Job job = GenerationTurns.this.waiting.poll();
            if (job == null) {
                this.idle.set(true);
                // One that came before that may have found no idle lane.
                if (!GenerationTurns.this.waiting.isEmpty()) {
                    GenerationTurns.this.wakeLane();
                }
                return;
            }

            this.running = job.step;
            try {
                job.runKernel();
            } catch (Throwable t) {
                // A kernel's exception goes to its future, so this is no kernel's. The lane is lost and the server
                // stops, but the server thread may be waiting for one of the other chunks.
                GenerationTurns.this.close();
                throw t;
            } finally {
                this.running = null;
                GenerationTurns.this.counts(job.step).finished.increment();
            }
            handle.signal();
        }

        @Override
        public String toString() {
            Step step = this.running;
            return step == null ? "the generation of chunks" : "the generation of chunks, step " + step;
        }
    }

    private final Queue<Job> waiting = new ConcurrentLinkedQueue<>();
    private final Lane[] lanes;
    private final Counts structures = new Counts();
    private final Counts biomes = new Counts();
    private final Counts terrain = new Counts();
    private final AtomicBoolean closed = new AtomicBoolean();

    /** @param lanes how many jobs run at a time; more than the pool's background workers are of no use */
    public GenerationTurns(TurnPool pool, int lanes) {
        if (lanes < 1 || lanes > pool.workerCount()) {
            throw new IllegalArgumentException(lanes + " lanes for " + pool.workerCount() + " workers");
        }

        this.lanes = new Lane[lanes];
        for (int i = 0; i < lanes; i++) {
            this.lanes[i] = new Lane(pool, i * pool.workerCount() / lanes);
        }
    }

    /**
     * What Minecraft gives a job of this step to. It takes every job and never makes the caller wait.
     *
     * @param minecraft where the job goes once this is closed
     */
    public Executor executor(Step step, Executor minecraft) {
        return command -> this.submit(new Job(step, command, minecraft));
    }

    public Progress progress(Step step) {
        Counts counts = this.counts(step);
        // The jobs that end during the call must not outnumber those that came.
        long finished = counts.finished.sum();
        long handedOver = counts.handedOver.sum();
        return new Progress(counts.submitted.sum(), finished, handedOver);
    }

    /**
     * Gives the jobs that wait, and all that come later, to Minecraft's executor. Those that run go on, and the end of
     * the pool waits for them. This doesn't, so it can't hold up the server thread, which Minecraft needs to save the
     * chunks. Calling it again does nothing.
     */
    @Override
    public void close() {
        if (!this.closed.compareAndSet(false, true)) {
            return;
        }

        this.handOverWaiting();
    }

    private void submit(Job job) {
        this.counts(job.step).submitted.increment();
        this.waiting.add(job);
        // Asked after the job is in the queue: either this sees the close, or the close sees the job.
        if (this.closed.get()) {
            this.handOverWaiting();
        } else {
            this.wakeLane();
        }
    }

    /** Signals one that is idle. If there is none, each looks at the queue again after its job. */
    private void wakeLane() {
        for (Lane lane : this.lanes) {
            if (lane.idle.get() && lane.idle.compareAndSet(true, false)) {
                lane.handle.signal();
                return;
            }
        }
    }

    /** Several threads may do it at the same time, and lanes may still take jobs, too. */
    private void handOverWaiting() {
        Job job;
        while ((job = this.waiting.poll()) != null) {
            this.counts(job.step).handedOver.increment();
            job.minecraft.execute(job.command);
        }
    }

    private Counts counts(Step step) {
        return switch (step) {
            case STRUCTURES -> this.structures;
            case BIOMES -> this.biomes;
            case TERRAIN -> this.terrain;
        };
    }
}
