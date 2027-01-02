package com.synsenetwork.vanadium.generation;

import com.synsenetwork.vanadium.turn.Turn;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import org.jspecify.annotations.Nullable;

import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Supplier;

/**
 * Runs Minecraft's own code for the structure starts, the biomes and the terrain of new chunks, and the search for the
 * structures that reach into them, in {@link TurnPriority#BACKGROUND} turns, so that exploration shares the workers
 * with the simulation instead of competing with it from Minecraft's threads. What a job computes, what it depends on
 * and who hears of its result stay Minecraft's.
 *
 * <p>A few owners, the lanes, take the jobs in the order of their arrival, one per turn. So no more than that many run
 * at a time. The queue has no limit of its own, because a job can't be refused without losing its chunk: it holds one
 * job at most for each chunk that Minecraft is generating, whose tickets limit those. Each structure search also
 * submits a bounded number of batches of possible starts.
 *
 * <p>Every job's future ends. If Minecraft's executor refuses a job after the {@linkplain #close close}, its future
 * fails with the refusal, because whoever waits for the chunk would otherwise wait forever.
 *
 * <p>Runs from the start of the server on, also while the clock is frozen. One per server, which
 * {@linkplain #close closes} it before the pool. Any thread.
 */
public final class GenerationTurns implements AutoCloseable {
    /** What Minecraft generates here. */
    public enum Step {
        STRUCTURES,
        REFERENCES,
        BIOMES,
        TERRAIN
    }

    /**
     * The jobs of one step since the start. Each ends up as finished, handed over or refused.
     *
     * @param submitted  all that Minecraft asked for
     * @param finished   those that ran in a turn, with what depended directly on them, also if they failed
     * @param handedOver those that Minecraft's executor got, because this was closed
     * @param refused    those that it didn't take then, whose futures have failed
     */
    public record Progress(long submitted, long finished, long handedOver, long refused) {
        /** Those that wait or run in a turn. */
        public long outstanding() {
            return this.submitted - this.finished - this.handedOver - this.refused;
        }
    }

    private static final class Counts {
        private final LongAdder submitted = new LongAdder();
        private final LongAdder finished = new LongAdder();
        private final LongAdder handedOver = new LongAdder();
        private final LongAdder refused = new LongAdder();
    }

    /**
     * @param command   the JDK's own task, which runs the kernel and completes the result, unless that is done already
     * @param result    what the caller got
     * @param minecraft where Minecraft would have run it
     */
    private record Job(Step step, Runnable command, CompletableFuture<?> result, Executor minecraft) {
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
                // A kernel's exception goes to its future, so this is no ordinary one of a kernel. The lane is lost and
                // the server stops, but the server thread may be waiting for this chunk or for one of the others.
                GenerationTurns.this.close();
                job.result.completeExceptionally(t);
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
    private final Counts references = new Counts();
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
     * {@link CompletableFuture#supplyAsync(Supplier, Executor)} in a turn. Takes every job, and never makes the caller
     * wait or throws a refusal at it.
     *
     * @param minecraft where the job goes once this is closed
     */
    public <T> CompletableFuture<T> supply(Step step, Supplier<T> kernel, Executor minecraft) {
        // The JDK hands out its task before the future that the task completes, and a job needs both.
        AtomicReference<Runnable> command = new AtomicReference<>();
        CompletableFuture<T> result = CompletableFuture.supplyAsync(kernel, command::set);
        this.submit(step, command.get(), result, minecraft);
        return result;
    }

    /** {@link #supply} for a kernel without a result, as {@link CompletableFuture#runAsync(Runnable, Executor)}. */
    public CompletableFuture<Void> run(Step step, Runnable kernel, Executor minecraft) {
        AtomicReference<Runnable> command = new AtomicReference<>();
        CompletableFuture<Void> result = CompletableFuture.runAsync(kernel, command::set);
        this.submit(step, command.get(), result, minecraft);
        return result;
    }

    public Progress progress(Step step) {
        Counts counts = this.counts(step);
        // The jobs that end during the call must not outnumber those that came.
        long finished = counts.finished.sum();
        long handedOver = counts.handedOver.sum();
        long refused = counts.refused.sum();
        return new Progress(counts.submitted.sum(), finished, handedOver, refused);
    }

    /**
     * Gives the jobs that wait, and all that come later, to Minecraft's executor. One that it refuses fails, and the
     * others still go there. Those that run go on, and the end of the pool waits for them. This doesn't, so it can't
     * hold up the server thread, which Minecraft needs to save the chunks. Calling it again does nothing.
     */
    @Override
    public void close() {
        if (!this.closed.compareAndSet(false, true)) {
            return;
        }

        this.handOverWaiting();
    }

    /** Package access lets tests supply a task that fails before it can complete its own future. */
    void submit(Step step, Runnable command, CompletableFuture<?> result, Executor minecraft) {
        this.counts(step).submitted.increment();
        this.waiting.add(new Job(step, command, result, minecraft));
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
            try {
                job.minecraft.execute(job.command);
            } catch (Throwable refusal) {
                // Counted first: who waits for the future may look at the counts.
                this.counts(job.step).refused.increment();
                job.result.completeExceptionally(refusal);
                continue;
            }
            this.counts(job.step).handedOver.increment();
        }
    }

    private Counts counts(Step step) {
        return switch (step) {
            case STRUCTURES -> this.structures;
            case REFERENCES -> this.references;
            case BIOMES -> this.biomes;
            case TERRAIN -> this.terrain;
        };
    }
}
