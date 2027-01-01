package com.synsenetwork.vanadium.generation;

import com.synsenetwork.vanadium.generation.GenerationTurns.Progress;
import com.synsenetwork.vanadium.generation.GenerationTurns.Step;
import com.synsenetwork.vanadium.live.Threads;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static com.synsenetwork.vanadium.live.Threads.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The jobs here are small stand-ins. Whether Minecraft's own give the same world is for the live suite. */
@Timeout(60)
final class GenerationTurnsTest {
    private static final Duration LIMIT = Duration.ofSeconds(30);

    /** A job that lasts until its gate opens. */
    private static final class HeldJob implements Supplier<String>, AutoCloseable {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch gate = new CountDownLatch(1);

        @Override
        public String get() {
            this.entered.countDown();
            await(this.gate, "the job was not released");
            return Thread.currentThread().getName();
        }

        /** Lets the job end, also when a check fails: the pool's close waits for it. */
        @Override
        public void close() {
            this.gate.countDown();
        }
    }

    private final AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();

    /** How many jobs Minecraft's executor was asked to run. */
    private final AtomicInteger minecraftJobs = new AtomicInteger();
    /** Runs them at once, unless a test needs threads of its own for them. */
    private Executor minecraft = Runnable::run;

    /** A lane that is busy, or that was signalled without a job, must not be given one that an idle lane could take. */
    @Test
    void jobsPassOneThatTakesLong() {
        try (TurnPool pool = this.pool(3, 2); HeldJob held = new HeldJob();
                GenerationTurns generation = new GenerationTurns(pool, 2)) {
            CompletableFuture<String> slow = this.submit(generation, Step.TERRAIN, held);
            await(held.entered, "the long job did not begin");

            for (int i = 0; i < 1_000; i++) {
                int number = i;
                if (i % 10 == 0) {
                    pool.signalAll();
                }
                CompletableFuture<Integer> next = this.submit(generation, Step.BIOMES, () -> number);
                await(next::isDone, "a job waits for the long one");
                assertEquals(number, next.join());
            }
            assertFalse(slow.isDone());

            held.gate.countDown();
            await(slow::isDone, "the long job did not end");
            assertTrue(slow.join().startsWith("Vanadium-Turn-"));
        }
        assertEquals(0, this.minecraftJobs.get());
        assertNull(this.failure.get());
    }

    /** With many more jobs than lanes, each runs once, no more at a time than there are lanes, and none is left. */
    @Test
    void aFloodOfJobsNeverTakesMoreThanTheLanes() {
        int threads = 4;
        int perThread = 2_000;
        int lanes = 3;
        AtomicIntegerArray runs = new AtomicIntegerArray(threads * perThread);
        AtomicInteger running = new AtomicInteger();
        AtomicInteger most = new AtomicInteger();

        try (TurnPool pool = this.pool(6, 5); GenerationTurns generation = new GenerationTurns(pool, lanes)) {
            Threads.runTogether(threads, LIMIT, index -> {
                for (int i = 0; i < perThread; i++) {
                    int number = index * perThread + i;
                    this.submit(generation, Step.TERRAIN, () -> {
                        most.accumulateAndGet(running.incrementAndGet(), Math::max);
                        runs.incrementAndGet(number);
                        running.decrementAndGet();
                        return number;
                    });
                }
            });
            await(() -> generation.progress(Step.TERRAIN).finished() == threads * perThread, "jobs were lost");
            assertEquals(0, generation.progress(Step.TERRAIN).outstanding());
            assertEquals(new Progress(0, 0, 0, 0), generation.progress(Step.BIOMES));
        }

        for (int i = 0; i < runs.length(); i++) {
            assertEquals(1, runs.get(i), "runs of job " + i);
        }
        assertTrue(most.get() <= lanes, most + " jobs ran at a time");
        assertEquals(0, this.minecraftJobs.get());
        assertNull(this.failure.get());
    }

    /** All lanes are held and more jobs wait, and still every other owner gets its turns. */
    @Test
    void theSimulationGoesOnWhileAllLanesAreBusy() {
        try (TurnPool pool = this.pool(2, 1); HeldJob held = new HeldJob();
                GenerationTurns generation = new GenerationTurns(pool, 1)) {
            this.submit(generation, Step.TERRAIN, held);
            await(held.entered, "the long job did not begin");
            List<CompletableFuture<Integer>> waiting = new ArrayList<>();
            for (int i = 0; i < 100; i++) {
                int number = i;
                waiting.add(this.submit(generation, Step.BIOMES, () -> number));
            }

            AtomicInteger turns = new AtomicInteger();
            TurnHandle mob = pool.admit(TurnPriority.ORDINARY, 0, (_, _) -> turns.incrementAndGet());
            assertNotNull(mob);
            for (int i = 1; i <= 100; i++) {
                int expected = i;
                mob.signal();
                await(() -> turns.get() == expected, "the mob waits for the generation");
            }
            assertEquals(100, generation.progress(Step.BIOMES).outstanding());
            assertEquals(1, generation.progress(Step.TERRAIN).outstanding());

            held.gate.countDown();
            await(() -> waiting.stream().allMatch(CompletableFuture::isDone), "the jobs that waited were lost");
        }
        assertNull(this.failure.get());
    }

    /** As with Minecraft's executor: who asked for the chunk hears of it, and the next job runs. */
    @Test
    void aJobThatFailsOnlyFailsItsFuture() {
        try (TurnPool pool = this.pool(1, 1); GenerationTurns generation = new GenerationTurns(pool, 1)) {
            IllegalStateException thrown = new IllegalStateException("a broken datapack");
            CompletableFuture<Integer> broken = this.submit(generation, Step.TERRAIN, () -> {
                throw thrown;
            });
            await(broken::isDone, "the failed job did not end");
            assertSame(thrown, assertThrows(CompletionException.class, broken::join).getCause());

            CompletableFuture<Integer> next = this.submit(generation, Step.TERRAIN, () -> 1);
            await(next::isDone, "the lane is lost");
            assertEquals(1, next.join());
            await(() -> generation.progress(Step.TERRAIN).equals(new Progress(2, 2, 0, 0)), "the jobs were miscounted");
        }
        assertNull(this.failure.get());
    }

    /**
     * A failure of the task itself costs the lane. The server thread may wait for this job or for one behind it.
     */
    @Test
    void aLostLaneLeavesNoJobBehind() {
        try (TurnPool pool = this.pool(1, 1); HeldJob held = new HeldJob();
                GenerationTurns generation = new GenerationTurns(pool, 1)) {
            this.submit(generation, Step.TERRAIN, held);
            await(held.entered, "the long job did not begin");
            IllegalStateException thrown = new IllegalStateException("the task failed to complete its future");
            CompletableFuture<Integer> broken = new CompletableFuture<>();
            generation.submit(Step.TERRAIN, () -> {
                throw thrown;
            }, broken, this.minecraft);
            CompletableFuture<Integer> behind = this.submit(generation, Step.TERRAIN, () -> 1);

            held.gate.countDown();
            await(behind::isDone, "a job waits for the lost lane");
            await(() -> this.failure.get() != null, "nobody heard of the failure");
            assertSame(thrown, this.failure.get());
            assertSame(thrown, assertFailed(broken));
            assertEquals(1, this.minecraftJobs.get());
            assertEquals(new Progress(3, 2, 1, 0), generation.progress(Step.TERRAIN));
        }
    }

    /**
     * The server thread closes this while a job runs that it can't wait for. The job ends in its turn, and everything
     * else on Minecraft's executor, also what the end of that job asks for.
     */
    @Test
    @SuppressWarnings("try") // The explicit close before the jobs end is what the test exercises.
    void closingHandsOverWhatWaitsAndWhatComesLater() {
        try (TurnPool pool = this.pool(1, 1); HeldJob held = new HeldJob();
                GenerationTurns generation = new GenerationTurns(pool, 1)) {
            CompletableFuture<String> running = this.submit(generation, Step.BIOMES, held);
            CompletableFuture<Integer> afterwards = running.thenCompose(
                    _ -> this.submit(generation, Step.TERRAIN, () -> 3));
            await(held.entered, "the long job did not begin");
            CompletableFuture<Integer> first = this.submit(generation, Step.TERRAIN, () -> 1);
            CompletableFuture<Integer> second = this.submit(generation, Step.TERRAIN, () -> 2);
            assertFalse(first.isDone());

            generation.close();
            generation.close();
            assertEquals(1, first.getNow(0));
            assertEquals(2, second.getNow(0));
            assertFalse(running.isDone());
            assertEquals(4, this.submit(generation, Step.TERRAIN, () -> 4).getNow(0));

            held.gate.countDown();
            pool.close();
            assertTrue(running.getNow("").startsWith("Vanadium-Turn-"));
            assertEquals(3, afterwards.getNow(0));
            assertEquals(new Progress(1, 1, 0, 0), generation.progress(Step.BIOMES));
            assertEquals(new Progress(4, 0, 4, 0), generation.progress(Step.TERRAIN));
        }
        assertEquals(4, this.minecraftJobs.get());
        assertNull(this.failure.get());
    }

    /** Nobody else would end its future. The jobs behind it still go to Minecraft, and the one that runs goes on. */
    @Test
    @SuppressWarnings("try") // The explicit close before the jobs end is what the test exercises.
    void aRefusedJobFailsAloneInTheMiddleOfTheOthers() {
        RejectedExecutionException refusal = new RejectedExecutionException("no more jobs");
        IllegalStateException thrown = new IllegalStateException("a broken datapack");
        AtomicInteger refusedRuns = new AtomicInteger();
        this.minecraft = command -> {
            if (this.minecraftJobs.get() == 2) {
                throw refusal;
            }
            command.run();
        };

        try (TurnPool pool = this.pool(1, 1); HeldJob held = new HeldJob();
                GenerationTurns generation = new GenerationTurns(pool, 1)) {
            CompletableFuture<String> running = this.submit(generation, Step.BIOMES, held);
            await(held.entered, "the long job did not begin");
            CompletableFuture<Integer> first = this.submit(generation, Step.TERRAIN, () -> 1);
            CompletableFuture<Integer> refused =
                    this.submit(generation, Step.TERRAIN, refusedRuns::incrementAndGet);
            CompletableFuture<Integer> afterRefused = refused.thenApply(number -> number + 1);
            CompletableFuture<Integer> broken = this.submit(generation, Step.TERRAIN, () -> {
                throw thrown;
            });
            CompletableFuture<Integer> last = this.submit(generation, Step.TERRAIN, () -> 4);

            generation.close();
            assertEquals(1, first.getNow(0));
            assertSame(refusal, assertFailed(refused));
            assertSame(refusal, assertFailed(afterRefused));
            assertSame(thrown, assertFailed(broken));
            assertEquals(4, last.getNow(0));
            assertFalse(running.isDone());
            assertEquals(new Progress(4, 0, 3, 1), generation.progress(Step.TERRAIN));
            assertEquals(0, generation.progress(Step.TERRAIN).outstanding());
            assertEquals(1, generation.progress(Step.BIOMES).outstanding());

            held.gate.countDown();
            pool.close();
            assertTrue(running.getNow("").startsWith("Vanadium-Turn-"));
            assertEquals(new Progress(1, 1, 0, 0), generation.progress(Step.BIOMES));
        }
        assertEquals(0, refusedRuns.get());
        assertEquals(4, this.minecraftJobs.get());
        assertNull(this.failure.get());
    }

    /** Whoever asks gets a failed future, not an exception. That may be a worker, whose turn must not fail either. */
    @Test
    @SuppressWarnings("try") // The explicit close before the jobs end is what the test exercises.
    void refusalsAfterTheCloseOnlyFailTheirFutures() {
        RejectedExecutionException refusal = new RejectedExecutionException("no more jobs");
        AtomicInteger runs = new AtomicInteger();
        this.minecraft = _ -> {
            throw refusal;
        };

        try (TurnPool pool = this.pool(1, 1); HeldJob held = new HeldJob();
                GenerationTurns generation = new GenerationTurns(pool, 1)) {
            CompletableFuture<String> running = this.submit(generation, Step.BIOMES, held);
            CompletableFuture<Integer> askedByWorker = running.thenCompose(
                    _ -> this.submit(generation, Step.TERRAIN, runs::incrementAndGet));
            await(held.entered, "the long job did not begin");
            generation.close();
            assertSame(refusal, assertFailed(this.submit(generation, Step.TERRAIN, runs::incrementAndGet)));
            assertSame(refusal, assertFailed(generation.run(Step.STRUCTURES, runs::incrementAndGet, this.minecraft)));

            held.gate.countDown();
            pool.close();
            assertTrue(running.getNow("").startsWith("Vanadium-Turn-"));
            assertSame(refusal, assertFailed(askedByWorker));
            assertSame(refusal, assertFailed(this.submit(generation, Step.TERRAIN, runs::incrementAndGet)));
            assertEquals(new Progress(1, 1, 0, 0), generation.progress(Step.BIOMES));
            assertEquals(new Progress(3, 0, 0, 3), generation.progress(Step.TERRAIN));
            assertEquals(new Progress(1, 0, 0, 1), generation.progress(Step.STRUCTURES));
        }
        assertEquals(0, runs.get());
        assertNull(this.failure.get());
    }

    /** What has a result already keeps it, and its kernel doesn't run: not in a turn, after a handover or a refusal. */
    @Test
    @SuppressWarnings("try") // The explicit close before the jobs end is what the test exercises.
    void endedJobsKeepTheirResultAndNeverRun() {
        AtomicInteger runs = new AtomicInteger();
        this.minecraft = command -> {
            if (this.minecraftJobs.get() > 1) {
                throw new RejectedExecutionException("no more jobs");
            }
            command.run();
        };

        try (TurnPool pool = this.pool(1, 1); HeldJob first = new HeldJob(); HeldJob second = new HeldJob();
                GenerationTurns generation = new GenerationTurns(pool, 1)) {
            this.submit(generation, Step.BIOMES, first);
            await(first.entered, "the first long job did not begin");
            CompletableFuture<Integer> inTurn = this.submit(generation, Step.TERRAIN, runs::incrementAndGet);
            this.submit(generation, Step.BIOMES, second);
            inTurn.cancel(false);
            first.gate.countDown();
            await(second.entered, "the second long job did not begin");
            assertEquals(new Progress(1, 1, 0, 0), generation.progress(Step.TERRAIN));

            CompletableFuture<Integer> handedOver = this.submit(generation, Step.TERRAIN, runs::incrementAndGet);
            CompletableFuture<Integer> refused = this.submit(generation, Step.TERRAIN, runs::incrementAndGet);
            CompletableFuture<Integer> completed = this.submit(generation, Step.TERRAIN, runs::incrementAndGet);
            handedOver.cancel(false);
            refused.cancel(false);
            completed.complete(-1);
            generation.close();

            for (CompletableFuture<Integer> cancelled : List.of(inTurn, handedOver, refused)) {
                assertThrows(CancellationException.class, cancelled::join);
            }
            assertEquals(-1, completed.getNow(0));
            assertEquals(new Progress(4, 1, 1, 2), generation.progress(Step.TERRAIN));
        }
        assertEquals(0, runs.get());
        assertNull(this.failure.get());
    }

    /** The failure was announced, so the chunk must not be touched any more. */
    @Test
    @SuppressWarnings("try") // The explicit close before the job comes is what the test exercises.
    void aJobThatWasKeptInSpiteOfItsRefusalDoesNothing() {
        RejectedExecutionException refusal = new RejectedExecutionException("no more jobs");
        Queue<Runnable> kept = new ConcurrentLinkedQueue<>();
        AtomicInteger runs = new AtomicInteger();
        this.minecraft = command -> {
            kept.add(command);
            throw refusal;
        };

        try (TurnPool pool = this.pool(1, 1); GenerationTurns generation = new GenerationTurns(pool, 1)) {
            generation.close();
            CompletableFuture<Integer> refused = this.submit(generation, Step.TERRAIN, runs::incrementAndGet);
            assertEquals(1, kept.size());
            kept.remove().run();
            assertSame(refusal, assertFailed(refused));
            assertEquals(new Progress(1, 0, 0, 1), generation.progress(Step.TERRAIN));
        }
        assertEquals(0, runs.get());
        assertNull(this.failure.get());
    }

    /** Jobs that ask for others arrive from several threads during the close and the end of the pool. */
    @Test
    @SuppressWarnings("try") // The explicit close before the jobs end is what the test exercises.
    void noJobIsLostOrRunTwiceWhenTheServerStops() {
        int threads = 4;
        int perThread = 500;
        for (int round = 0; round < 20; round++) {
            AtomicInteger runs = new AtomicInteger();
            List<List<CompletableFuture<Integer>>> chunks = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                chunks.add(new ArrayList<>());
            }

            // A thread like Minecraft's: in the caller, each job that asks for another would nest deeper.
            try (ExecutorService worker = Executors.newSingleThreadExecutor(); TurnPool pool = this.pool(3, 2);
                    GenerationTurns generation = new GenerationTurns(pool, 2)) {
                this.minecraft = worker;
                Threads.runTogether(threads + 1, LIMIT, index -> {
                    if (index == threads) {
                        await(() -> runs.get() > threads * perThread / 4, "the jobs did not begin");
                        generation.close();
                        pool.close();
                        return;
                    }
                    for (int i = 0; i < perThread; i++) {
                        chunks.get(index).add(this.submit(generation, Step.BIOMES, runs::incrementAndGet)
                                .thenCompose(_ -> this.submit(generation, Step.TERRAIN, runs::incrementAndGet)));
                    }
                });

                for (List<CompletableFuture<Integer>> futures : chunks) {
                    for (CompletableFuture<Integer> future : futures) {
                        await(future::isDone, "a job was lost");
                    }
                }
                assertEquals(2 * threads * perThread, runs.get());
                for (Step step : List.of(Step.BIOMES, Step.TERRAIN)) {
                    Progress progress = generation.progress(step);
                    assertEquals(threads * perThread, progress.submitted());
                    await(() -> generation.progress(step).outstanding() == 0, "the jobs were miscounted");
                }
            }
        }
        assertNull(this.failure.get());
    }

    private TurnPool pool(int workers, int backgroundWorkers) {
        return new TurnPool(workers, 64, backgroundWorkers, (_, thrown) -> this.failure.compareAndSet(null, thrown));
    }

    private <T> CompletableFuture<T> submit(GenerationTurns generation, Step step, Supplier<T> job) {
        return generation.supply(step, job, command -> {
            this.minecraftJobs.incrementAndGet();
            this.minecraft.execute(command);
        });
    }

    /** What the future has failed with. It must have by then. */
    private static Throwable assertFailed(CompletableFuture<?> future) {
        assertTrue(future.isDone(), "the future never ends");
        return assertThrows(CompletionException.class, future::join).getCause();
    }
}
