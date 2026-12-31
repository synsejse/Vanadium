package com.synsenetwork.vanadium.tick;

import com.synsenetwork.vanadium.concurrent.Interactions;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.function.Consumer;
import java.util.stream.IntStream;

import static com.synsenetwork.vanadium.live.Threads.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class TickSchedulerTest {
    /** Tasks in a square of chunks, each of which looks for tasks that run in its neighbours meanwhile. */
    private static final class OverlapCheck {
        private final int size;

        /** How many tasks run in a chunk, by x * size + z. */
        private final AtomicIntegerArray running;
        private final AtomicInteger violations = new AtomicInteger();
        private final AtomicInteger executed = new AtomicInteger();

        private OverlapCheck(int size) {
            this.size = size;
            this.running = new AtomicIntegerArray(size * size);
        }

        private Runnable task(int x, int z, long nanos) {
            return () -> {
                this.running.incrementAndGet(x * this.size + z);
                for (int otherX = Math.max(0, x - 1); otherX < Math.min(this.size, x + 2); otherX++) {
                    for (int otherZ = Math.max(0, z - 1); otherZ < Math.min(this.size, z + 2); otherZ++) {
                        if ((otherX != x || otherZ != z) && this.running.get(otherX * this.size + otherZ) > 0) {
                            this.violations.incrementAndGet();
                        }
                    }
                }
                spin(nanos);
                this.executed.incrementAndGet();
                this.running.decrementAndGet(x * this.size + z);
            };
        }
    }

    /** A task for a wave that should get so many threads: whoever runs it waits for the others, then works a while. */
    private static final class Participants implements Runnable {
        private final CountDownLatch gate;
        private final long nanos;
        private final Set<Thread> threads = ConcurrentHashMap.newKeySet();
        private final AtomicInteger running = new AtomicInteger();

        /** The most threads that ran the task at the same time. */
        private final AtomicInteger most = new AtomicInteger();

        private Participants(int expected) {
            this(expected, 0);
        }

        private Participants(int expected, long nanos) {
            this.gate = new CountDownLatch(expected);
            this.nanos = nanos;
        }

        @Override
        public void run() {
            this.most.accumulateAndGet(this.running.incrementAndGet(), Math::max);
            this.threads.add(Thread.currentThread());
            this.gate.countDown();
            try {
                assertTrue(this.gate.await(5, TimeUnit.SECONDS),
                        () -> "the wave did not get " + this.gate.getCount() + " more participants");
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
            spin(this.nanos);
            this.running.decrementAndGet();
        }
    }

    @Test
    void runsEveryEnqueuedTaskExactlyOnce() {
        AtomicIntegerArray runs = new AtomicIntegerArray(256);
        try (WorkerPool pool = new WorkerPool(4)) {
            TickScheduler scheduler = new TickScheduler(pool, new Interactions(pool), 8, null);
            RegionGrid grid = new RegionGrid(Stage.CHUNK);
            scheduler.begin(grid);
            for (int i = 0; i < 256; i++) {
                int task = i;
                grid.enqueue(task / 16, task % 16, () -> runs.incrementAndGet(task));
            }
            scheduler.run(grid);
            for (int i = 0; i < 256; i++) {
                assertEquals(1, runs.get(i), "runs of task " + i);
            }
        }
    }

    @Test
    void runClearsStageSoNextTickStartsFresh() {
        try (WorkerPool pool = new WorkerPool(2)) {
            TickScheduler scheduler = new TickScheduler(pool, new Interactions(pool), 8, null);
            RegionGrid grid = new RegionGrid(Stage.CHUNK);
            AtomicInteger runs = new AtomicInteger();
            scheduler.begin(grid);
            grid.enqueue(0, 0, runs::incrementAndGet);
            scheduler.run(grid);
            // Nothing queued this time.
            scheduler.run(grid);
            assertEquals(1, runs.get());
        }
    }

    @Test
    void wavesNeverRunChunksWithinIsolationTogether() {
        int size = 12;
        OverlapCheck chunks = new OverlapCheck(size);
        int queued = 0;
        try (WorkerPool pool = new WorkerPool(8)) {
            TickScheduler scheduler = new TickScheduler(pool, new Interactions(pool), 1, null);
            RegionGrid grid = new RegionGrid(Stage.BLOCK_ENTITY);
            for (int round = 0; round < 40; round++) {
                scheduler.begin(grid);
                for (int x = 0; x < size; x++) {
                    for (int z = 0; z < size; z++) {
                        int tasks = 1 + (x * 7 + z * 3 + round) % 4;
                        for (int i = 0; i < tasks; i++) {
                            grid.enqueue(x, z, chunks.task(x, z, 0));
                        }
                        queued += tasks;
                    }
                }
                scheduler.run(grid);
            }
            assertEquals(queued, chunks.executed.get());
            assertEquals(0, chunks.violations.get(), "chunks within isolation overlapped");
        }
    }

    @Test
    void heavyRegionsSwitchToClaimingAndKeepIsolation() {
        int size = 6;
        OverlapCheck chunks = new OverlapCheck(size);
        try (WorkerPool pool = new WorkerPool(6)) {
            TickScheduler scheduler = new TickScheduler(pool, new Interactions(pool), 1, null);
            RegionGrid grid = new RegionGrid(Stage.BLOCK_ENTITY);
            for (int round = 0; round < 6; round++) {
                scheduler.begin(grid);
                for (int x = 0; x < size; x++) {
                    for (int z = 0; z < size; z++) {
                        // Heavy enough that, once measured, regions run by dynamic claiming.
                        grid.enqueue(x, z, chunks.task(x, z, 150_000));
                    }
                }
                scheduler.run(grid);
            }
            assertEquals(6 * size * size, chunks.executed.get());
            assertEquals(0, chunks.violations.get(), "chunks within isolation overlapped");
        }
    }

    private static void spin(long nanos) {
        long end = System.nanoTime() + nanos;
        while (System.nanoTime() < end) {
            Thread.onSpinWait();
        }
    }

    @Test
    void wavesKeepEnqueueOrderWithinChunks() {
        List<List<Integer>> seen = new ArrayList<>();
        for (int chunk = 0; chunk < 9; chunk++) {
            seen.add(Collections.synchronizedList(new ArrayList<>()));
        }
        try (WorkerPool pool = new WorkerPool(4)) {
            TickScheduler scheduler = new TickScheduler(pool, new Interactions(pool), 2, null);
            RegionGrid grid = new RegionGrid(Stage.CHUNK);
            scheduler.begin(grid);
            for (int i = 0; i < 50; i++) {
                int task = i;
                for (int chunk = 0; chunk < 9; chunk++) {
                    List<Integer> seenInChunk = seen.get(chunk);
                    grid.enqueue((chunk % 3) * 2, (chunk / 3) * 2, () -> seenInChunk.add(task));
                }
            }
            scheduler.run(grid);

            List<Integer> enqueued = IntStream.range(0, 50).boxed().toList();
            for (List<Integer> seenInChunk : seen) {
                assertEquals(enqueued, seenInChunk);
            }
        }
    }

    @Test
    void participantsFollowEstimatedWork() {
        try (WorkerPool pool = new WorkerPool(15)) {
            TickScheduler scheduler = scheduler(pool, 1, 2_000);
            assertEquals(16, scheduler.participants(1000, 0), "unknown cost must use every worker");
            assertEquals(3, scheduler.participants(3, 0));
            assertEquals(1, scheduler.participants(1000, 1_000), "a wave cheaper than one thread's cost runs inline");
            assertEquals(10, scheduler.participants(1000, 200_000));
            assertEquals(4, scheduler.participants(4, 200_000), "never more participants than tasks");
            assertEquals(16, scheduler.participants(1000, 1e9), "never more participants than threads");
            assertEquals(16, scheduler(pool, 1, 0).participants(1000, 1_000));
            // Every slice grows with the wave: twice the participants for four times the work.
            assertEquals(2 * scheduler.participants(1000, 50_000), scheduler.participants(1000, 200_000));
        }
    }

    private static TickScheduler scheduler(WorkerPool pool, int isolation, double participantCostNanos) {
        return new TickScheduler(pool, new Interactions(pool), isolation, participantCostNanos, 0.8, null);
    }

    @Test
    void flatWavesGetNoMoreThreadsThanFinishWhileTheLongestTaskRuns() {
        try (WorkerPool pool = new WorkerPool(35)) {
            TickScheduler scheduler = scheduler(pool, 1, 1);
            assertEquals(36, scheduler.flatParticipants(600, 60e6, 0), "unknown longest task: every worker");
            // 60 ms with a 2.5 ms task: the other 57.5 ms over 2 ms slices is 29 threads, plus the one running it.
            assertEquals(30, scheduler.flatParticipants(600, 60e6, 2.5e6));
            // Short tasks (a balanced wave) bound nothing.
            assertEquals(36, scheduler.flatParticipants(4096, 60e6, 50_000));
            // A task nearly as long as the whole wave: one more thread runs what is left; the whole wave, none.
            assertEquals(2, scheduler.flatParticipants(600, 60e6, 50e6));
            assertEquals(1, scheduler.flatParticipants(600, 60e6, 60e6));
            // The work estimate still bounds first.
            assertEquals(1, scheduler(pool, 1, 1e9).flatParticipants(600, 60e6, 2.5e6));

            TickScheduler unbounded = new TickScheduler(pool, new Interactions(pool), 1, 1, 0, null);
            assertEquals(36, unbounded.flatParticipants(600, 60e6, 2.5e6), "a share of 0 never bounds");
        }
    }

    @Test
    void cheapMeasuredWavesRunOnTheCaller() {
        try (WorkerPool pool = new WorkerPool(4)) {
            // Involving a thread "costs" a second, so any measured wave runs inline; the first is unmeasured.
            TickScheduler scheduler = scheduler(pool, 1, 1e9);
            RegionGrid grid = new RegionGrid(Stage.BLOCK_ENTITY);
            checkMeasuredWaveRunsOnTheCaller(task -> runRegions(scheduler, grid, 5, 4, task));
            checkMeasuredWaveRunsOnTheCaller(task ->
                    scheduler.runFlat(Stage.ENTITY, Collections.nCopies(5, task)));
            checkMeasuredWaveRunsOnTheCaller(task ->
                    scheduler.prepare(PreparationKind.SPAWN_COUNTS, Collections.nCopies(5, task)));
        }
    }

    /** Runs two waves of the same kind, whose tasks are five times the one it is given. */
    private static void checkMeasuredWaveRunsOnTheCaller(Consumer<Runnable> wave) {
        Participants unmeasured = new Participants(5);
        wave.accept(unmeasured);
        assertEquals(5, unmeasured.threads.size());

        Participants measured = new Participants(1);
        wave.accept(measured);
        assertEquals(Set.of(Thread.currentThread()), measured.threads);
    }

    /** Runs the task in this many regions at once, one chunk each, with the spacing (in chunks) between them. */
    private static void runRegions(TickScheduler scheduler, RegionGrid grid, int regions, int spacing, Runnable task) {
        scheduler.begin(grid);
        for (int i = 0; i < regions; i++) {
            grid.enqueue(i * spacing, 0, task);
        }
        scheduler.run(grid);
    }

    @Test
    void expensiveMeasuredWavesKeepEveryWorker() {
        try (WorkerPool pool = new WorkerPool(3)) {
            TickScheduler scheduler = scheduler(pool, 1, 1);
            RegionGrid grid = new RegionGrid(Stage.BLOCK_ENTITY);
            for (int round = 0; round < 3; round++) {
                Participants participants = new Participants(4, 1_000_000);
                runRegions(scheduler, grid, 4, 4, participants);
                assertEquals(4, participants.threads.size());
            }
        }
    }

    @Test
    void spawnParticipantCeilingBoundsOnlySpawningWaves() {
        try (WorkerPool pool = new WorkerPool(5)) {
            // A zero participant cost always estimates every worker, so only the ceiling can lower it.
            TickScheduler scheduler = new TickScheduler(pool, new Interactions(pool), 1, 0, 0.8, 2);
            // Cheap regions (dataflow), then heavy ones (claiming once measured): two overlap, never a third.
            RegionGrid spawning = new RegionGrid(Stage.SPAWNING);
            for (int round = 0; round < 3; round++) {
                Participants participants = new Participants(2, 150_000);
                runRegions(scheduler, spawning, 8, 8, participants);
                assertEquals(2, participants.threads.size());
                assertEquals(2, participants.most.get());
            }

            for (Stage unbounded : List.of(Stage.CHUNK, Stage.BLOCK_ENTITY)) {
                Participants participants = new Participants(6);
                runRegions(scheduler, new RegionGrid(unbounded), 6, 8, participants);
                assertEquals(6, participants.threads.size());
            }
        }
    }

    /** A ceiling of 1 is the attempt-only serial arm: regions run in plan order on the caller, which may then block. */
    @Test
    void spawnParticipantCeilingOfOneRunsInlineWithoutDeferral() {
        try (WorkerPool pool = new WorkerPool(4)) {
            TickScheduler scheduler = new TickScheduler(pool, new Interactions(pool), 1, 0, 0.8, 1);
            Participants spawning = new Participants(1);
            AtomicInteger inParallelWave = new AtomicInteger();
            runRegions(scheduler, new RegionGrid(Stage.SPAWNING), 6, 8, () -> {
                spawning.run();
                if (CurrentWave.isParallelWaveCaller() || CurrentWave.isWorkerThread()) {
                    inParallelWave.incrementAndGet();
                }
            });
            assertEquals(Set.of(Thread.currentThread()), spawning.threads);
            assertEquals(1, spawning.most.get());
            assertEquals(0, inParallelWave.get(), "inline spawn tasks run as on the server thread: nothing defers");

            Participants chunks = new Participants(5);
            runRegions(scheduler, new RegionGrid(Stage.CHUNK), 5, 8, chunks);
            assertEquals(5, chunks.threads.size());
        }
    }

    @Test
    void defaultSchedulerHasNoSpawnCeiling() {
        try (WorkerPool pool = new WorkerPool(3)) {
            Interactions interactions = new Interactions(pool);
            TickScheduler scheduler = new TickScheduler(pool, interactions, 1, null);
            assertNull(scheduler.spawnParticipants());
            assertEquals("auto", scheduler.spawnParticipantsLabel());
            assertEquals("2", new TickScheduler(pool, interactions, 1, 2).spawnParticipantsLabel());
            assertThrows(IllegalArgumentException.class, () -> new TickScheduler(pool, interactions, 1, 0));

            Participants spawning = new Participants(4);
            runRegions(scheduler(pool, 1, 0), new RegionGrid(Stage.SPAWNING), 4, 8, spawning);
            assertEquals(4, spawning.threads.size());
        }
    }

    @Test
    void wavesFinishOtherRegionsAndPropagateFailure() {
        try (WorkerPool pool = new WorkerPool(4)) {
            TickScheduler scheduler = new TickScheduler(pool, new Interactions(pool), 1, null);
            RegionGrid grid = new RegionGrid(Stage.CHUNK);
            AtomicInteger completed = new AtomicInteger();
            IllegalStateException boom = new IllegalStateException("boom");
            Runnable failing = () -> {
                throw boom;
            };
            scheduler.begin(grid);
            for (int x = 0; x < 6; x++) {
                for (int z = 0; z < 6; z++) {
                    grid.enqueue(x, z, x == 2 && z == 3 ? failing : completed::incrementAndGet);
                }
            }
            RuntimeException thrown = assertThrows(RuntimeException.class, () -> scheduler.run(grid));
            assertSame(boom, thrown.getCause());
            assertEquals(35, completed.get());

            // The stage resets even after a failure.
            AtomicInteger runs = new AtomicInteger();
            scheduler.begin(grid);
            grid.enqueue(0, 0, runs::incrementAndGet);
            scheduler.run(grid);
            assertEquals(1, runs.get());
        }
    }

    @Test
    void conflictBoundRegionWavesCapParticipantsToClusterConcurrency() {
        try (WorkerPool pool = new WorkerPool(7)) {
            TickScheduler scheduler = scheduler(pool, 2, 0);
            // Single 3x3 cluster at isolation = 2: all regions conflict, so the wave stays on the caller thread.
            Participants alone = new Participants(1);
            RegionGrid one = new RegionGrid(Stage.BLOCK_ENTITY);
            scheduler.begin(one);
            enqueueCluster(one, 0, alone);
            scheduler.run(one);
            assertEquals(Set.of(Thread.currentThread()), alone.threads, "single-clique wave should not wake workers");

            // Two isolated 3x3 clusters at isolation = 2: at most 2 participants can run concurrently.
            Participants both = new Participants(2);
            RegionGrid two = new RegionGrid(Stage.SCHEDULED_TICK);
            scheduler.begin(two);
            enqueueCluster(two, 0, both);
            enqueueCluster(two, 20, both);
            scheduler.run(two);
            assertEquals(2, both.threads.size(), "two isolated cliques should involve only 2 threads, not all 8");
        }
    }

    /** Queues the task four times in each of 3x3 chunks. */
    private static void enqueueCluster(RegionGrid grid, int fromX, Runnable task) {
        for (int x = fromX; x < fromX + 3; x++) {
            for (int z = 0; z < 3; z++) {
                for (int i = 0; i < 4; i++) {
                    grid.enqueue(x, z, task);
                }
            }
        }
    }

    /** The same chunk of two levels runs at the same time, while neighbours within one level never do. */
    @Test
    void levelsShareAWaveWithoutConflicting() {
        try (WorkerPool pool = new WorkerPool(4)) {
            TickScheduler scheduler = scheduler(pool, 2, 0);
            RegionGrid grid = new RegionGrid(Stage.BLOCK_ENTITY);
            CyclicBarrier bothLevels = new CyclicBarrier(2);
            AtomicIntegerArray running = new AtomicIntegerArray(2);
            AtomicInteger overlaps = new AtomicInteger();
            AtomicInteger executed = new AtomicInteger();

            for (int round = 0; round < 3; round++) {
                scheduler.begin(grid);
                for (int i = 0; i < 2; i++) {
                    int level = i;
                    grid.selectWorld("level" + level);
                    for (int chunkX = 0; chunkX < 2; chunkX++) {
                        boolean meetsOtherLevel = chunkX == 0;
                        grid.enqueue(chunkX, 0, () -> {
                            if (running.getAndIncrement(level) > 0) {
                                overlaps.incrementAndGet();
                            }
                            try {
                                if (meetsOtherLevel) {
                                    await(bothLevels);
                                }
                                executed.incrementAndGet();
                            } finally {
                                running.decrementAndGet(level);
                            }
                        });
                    }
                }
                scheduler.run(grid);
            }

            assertEquals(12, executed.get());
            assertEquals(0, overlaps.get(), "neighbouring chunks of one level overlapped");
        }
    }
}
