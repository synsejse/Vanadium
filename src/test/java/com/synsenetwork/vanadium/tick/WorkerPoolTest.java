package com.synsenetwork.vanadium.tick;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;
import java.util.stream.IntStream;

import static com.synsenetwork.vanadium.live.Threads.await;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class WorkerPoolTest {
    /** Spin budgets and gaps between ticks, in nanoseconds: no test lasts as long. */
    private static final long MINUTE = 60_000_000_000L;
    private static final long HOUR = 3_600_000_000_000L;

    /** Where a wave's caller is when it is interrupted. */
    private enum Interruption { IN_TASK, AT_BARRIER }

    @Test
    void closeWaitsForWorkersWithoutInterruptingThem() throws Exception {
        WorkerPool pool = new WorkerPool(1);
        CountDownLatch workerStarted = new CountDownLatch(1);
        CountDownLatch releaseWorker = new CountDownLatch(1);
        CountDownLatch closing = new CountDownLatch(1);
        CountDownLatch closed = new CountDownLatch(1);
        AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();

        Runnable task = () -> {
            if (CurrentWave.isWorkerThread()) {
                workerStarted.countDown();
                await(releaseWorker);
            } else {
                await(workerStarted);
            }
        };
        Thread caller = new Thread(() -> {
            try {
                pool.runWave(List.of(task, task));
            } catch (Throwable t) {
                failure.set(t);
            }
        });
        Thread closer = new Thread(() -> {
            closing.countDown();
            pool.close();
            closed.countDown();
        });

        try {
            caller.start();
            await(workerStarted);
            closer.start();
            await(closing);
            assertFalse(closed.await(100, TimeUnit.MILLISECONDS), "close returned with a worker still active");
            releaseWorker.countDown();
            await(closed);
            caller.join(5000);
            assertFalse(caller.isAlive());
            assertNull(failure.get(), "closing the pool interrupted an active worker");
        } finally {
            releaseWorker.countDown();
            caller.join(5000);
            closer.join(5000);
            pool.close();
        }
    }

    @Test
    void interruptedCallerStillWaitsForWorkers() throws Exception {
        checkInterruptedBarrier(Interruption.AT_BARRIER, null);
    }

    @Test
    void alreadyInterruptedCallerStillWaitsForWorkers() throws Exception {
        checkInterruptedBarrier(Interruption.IN_TASK, null);
    }

    @Test
    void interruptionPreservesBarrierAndTaskFailure() throws Exception {
        checkInterruptedBarrier(Interruption.IN_TASK, new IllegalStateException("task failed"));
    }

    /** @param taskFailure what the caller's own task throws, or null */
    private static void checkInterruptedBarrier(Interruption interruption, @Nullable RuntimeException taskFailure)
            throws Exception {
        WorkerPool pool = new WorkerPool(1);
        CountDownLatch workerStarted = new CountDownLatch(1);
        CountDownLatch callerTaskFinished = new CountDownLatch(1);
        CountDownLatch releaseWorker = new CountDownLatch(1);
        CountDownLatch returned = new CountDownLatch(1);
        AtomicBoolean workerFinished = new AtomicBoolean();
        AtomicBoolean finishedAtReturn = new AtomicBoolean();
        AtomicBoolean interruptedAtReturn = new AtomicBoolean();
        AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();
        Runnable task = () -> {
            if (CurrentWave.isWorkerThread()) {
                workerStarted.countDown();
                await(releaseWorker);
                workerFinished.set(true);
                return;
            }

            await(workerStarted);
            if (interruption == Interruption.IN_TASK) {
                Thread.currentThread().interrupt();
            }
            callerTaskFinished.countDown();
            if (taskFailure != null) {
                throw taskFailure;
            }
        };

        Thread caller = new Thread(() -> {
            try {
                pool.runWave(List.of(task, task));
            } catch (Throwable t) {
                failure.set(t);
            } finally {
                finishedAtReturn.set(workerFinished.get());
                interruptedAtReturn.set(Thread.currentThread().isInterrupted());
                returned.countDown();
            }
        }, "wave-test-caller");
        caller.setDaemon(true);

        try {
            caller.start();
            await(callerTaskFinished);
            if (interruption == Interruption.AT_BARRIER) {
                awaitCondition("the caller did not leave its task and park at the wave barrier",
                        () -> caller.getState() == Thread.State.WAITING);
                caller.interrupt();
            }
            assertFalse(returned.await(100, TimeUnit.MILLISECONDS),
                    "interruption must not let the caller leave a worker running");
            releaseWorker.countDown();
            await(returned);

            assertTrue(finishedAtReturn.get());
            assertTrue(interruptedAtReturn.get(), "restore the interrupt flag after the barrier");
            if (taskFailure == null) {
                assertNull(failure.get());
            } else {
                assertSame(taskFailure, assertInstanceOf(RuntimeException.class, failure.get()).getCause());
            }
        } finally {
            releaseWorker.countDown();
            caller.join(5000);
            pool.close();
        }
    }

    private static void awaitCondition(String failure, BooleanSupplier condition) {
        assertTrue(awaitConditionFor(5000, condition), failure);
    }

    /** Polls the condition for up to {@code millis}; true as soon as it holds. */
    private static boolean awaitConditionFor(long millis, BooleanSupplier condition) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }

            sleep(1);
        }
        return condition.getAsBoolean();
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void taskListsCanBeClearedAndReusedAfterEachWave() {
        List<Runnable> tasks = new ArrayList<>();
        AtomicInteger completed = new AtomicInteger();
        int expected = 0;
        try (WorkerPool pool = new WorkerPool(4)) {
            for (int wave = 0; wave < 500; wave++) {
                int count = wave % 2 == 0 ? 2 : 64;
                for (int i = 0; i < count; i++) {
                    tasks.add(completed::incrementAndGet);
                }
                pool.runWave(tasks);
                tasks.clear();
                expected += count;
                assertEquals(expected, completed.get());
            }
        }
    }

    @Test
    void supportsSequentialListsAndOtherCollections() {
        AtomicInteger completed = new AtomicInteger();
        List<Runnable> tasks = List.of(completed::incrementAndGet, completed::incrementAndGet);
        try (WorkerPool pool = new WorkerPool(2)) {
            pool.runWave(new LinkedList<>(tasks));
            pool.runWave(new LinkedHashSet<>(tasks));
            assertEquals(4, completed.get());
        }
    }

    @Test
    void runWaveRunsEveryTask() {
        AtomicIntegerArray visits = new AtomicIntegerArray(200);
        try (WorkerPool pool = new WorkerPool(4)) {
            pool.runWave(tasks(200, visits::incrementAndGet));
            assertEachRanOnce(visits, "a plain wave");
        }
    }

    /** A task per index that runs the body with it. */
    private static List<Runnable> tasks(int count, IntConsumer body) {
        List<Runnable> tasks = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            int index = i;
            tasks.add(() -> body.accept(index));
        }
        return tasks;
    }

    private static void assertEachRanOnce(AtomicIntegerArray visits, String wave) {
        for (int i = 0; i < visits.length(); i++) {
            assertEquals(1, visits.get(i), "runs of task " + i + " in " + wave);
        }
    }

    @Test
    void closedPoolFinishesWaveBeforeRejecting() {
        WorkerPool pool = new WorkerPool(1);
        pool.close();
        AtomicInteger completed = new AtomicInteger();
        List<Runnable> tasks = List.of(completed::incrementAndGet, completed::incrementAndGet);
        assertThrows(RejectedExecutionException.class, () -> pool.runWave(tasks));
        assertEquals(2, completed.get());
    }

    /** A one-task wave runs inline: its task has finished, on the caller, before runWave returns. */
    @Test
    void oneTaskWaveFinishesBeforeRunWaveReturns() {
        // Unsynchronized on purpose: only the caller touches it.
        List<String> order = new ArrayList<>();
        try (WorkerPool pool = new WorkerPool(2)) {
            pool.runWave(List.of(() -> order.add("task on " + Thread.currentThread().getName())));
            order.add("returned");
            assertEquals(List.of("task on " + Thread.currentThread().getName(), "returned"), order);
        }
    }

    @Test
    void runWavePropagatesTaskFailure() {
        Runnable failing = () -> {
            throw new IllegalStateException("boom");
        };
        try (WorkerPool pool = new WorkerPool(2)) {
            assertThrows(IllegalStateException.class, () -> pool.runWave(List.of(failing)));
        }
    }

    @Test
    void emptyWaveIsANoop() {
        try (WorkerPool pool = new WorkerPool(2)) {
            pool.runWave(List.of());
        }
    }

    /** The gate forces both hands to be busy at once, so the helper provably runs one task. */
    @Test
    void poolThreadsReportAsWorkers() {
        AtomicBoolean anyOnWorker = new AtomicBoolean();
        CyclicBarrier gate = new CyclicBarrier(2);
        Runnable task = () -> {
            if (CurrentWave.isWorkerThread()) {
                anyOnWorker.set(true);
            }
            await(gate);
        };
        try (WorkerPool pool = new WorkerPool(2)) {
            pool.runWave(List.of(task, task));
            assertTrue(anyOnWorker.get(), "at least one task should run on a pool worker");
            assertFalse(CurrentWave.isWorkerThread(), "main thread must not report as a worker");
        }
    }

    /**
     * The first task ends only when all others have: with several per claim some of them would be queued up behind it.
     */
    @Test
    void singlyClaimedTasksNeverWaitBehindAnother() {
        CountDownLatch others = new CountDownLatch(199);
        List<Runnable> tasks = new ArrayList<>(Collections.nCopies(199, others::countDown));
        tasks.addFirst(() -> await(others, () -> others.getCount() + " tasks waited"));
        try (WorkerPool pool = new WorkerPool(1)) {
            pool.runWaveSingly(tasks, null, 2, null);
        }
    }

    @Test
    void singleTaskRunsOnCaller() {
        AtomicReference<@Nullable Thread> ranOn = new AtomicReference<>();
        AtomicBoolean wasWorker = new AtomicBoolean(true);
        try (WorkerPool pool = new WorkerPool(4)) {
            pool.runWave(List.of(() -> {
                ranOn.set(Thread.currentThread());
                wasWorker.set(CurrentWave.isWorkerThread());
            }));
            assertSame(Thread.currentThread(), ranOn.get(), "single-task wave must run on the caller");
            assertFalse(wasWorker.get(), "caller must not report as a worker");
        }
    }

    /** With one worker, the wave can only complete if the caller runs the second gated task. */
    @Test
    void callerParticipates() {
        Set<Thread> ran = ConcurrentHashMap.newKeySet();
        CyclicBarrier gate = new CyclicBarrier(2);
        Runnable task = () -> {
            ran.add(Thread.currentThread());
            await(gate);
        };
        try (WorkerPool pool = new WorkerPool(1)) {
            // The wave's caller is not this thread: assertTimeoutPreemptively runs its lambda on another one.
            Thread caller = assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                pool.runWave(List.of(task, task));
                return Thread.currentThread();
            });
            assertTrue(ran.contains(caller), "caller must execute a task, not just block");
        }
    }

    @Test
    void errorPropagatesAndOthersComplete() {
        AtomicInteger completed = new AtomicInteger();
        List<Runnable> tasks = new ArrayList<>(Collections.nCopies(50, completed::incrementAndGet));
        tasks.add(25, () -> {
            throw new IllegalStateException("boom");
        });
        try (WorkerPool pool = new WorkerPool(4)) {
            assertThrows(RuntimeException.class, () -> pool.runWave(tasks));
            assertEquals(50, completed.get(), "all non-throwing tasks must still run");
        }
    }

    @Test
    void highContentionAllRun() {
        AtomicInteger counter = new AtomicInteger();
        try (WorkerPool pool = new WorkerPool(4)) {
            pool.runWave(Collections.nCopies(10_000, counter::incrementAndGet));
            assertEquals(10_000, counter.get());
        }
    }

    /** It runs inline with no helpers: nothing overlaps it. */
    @Test
    void aWaveOfOneTaskIsNotParallel() {
        assertFalse(CurrentWave.isInWave());
        AtomicBoolean inWave = new AtomicBoolean(true);
        try (WorkerPool pool = new WorkerPool(2)) {
            pool.runWave(List.of(() -> inWave.set(CurrentWave.isInWave())));
        }
        assertFalse(inWave.get());
    }

    @Test
    void callerAndHelpersQueueWorkForAfterTheWave() {
        AtomicBoolean callerInWave = new AtomicBoolean();
        AtomicBoolean workerQueued = new AtomicBoolean();
        AtomicBoolean queuedInWave = new AtomicBoolean(true);
        List<String> order = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch callerDone = new CountDownLatch(1);
        CountDownLatch workerDone = new CountDownLatch(1);
        // Each participant takes one task: the caller waits for the helper's, which waits for the caller's checks.
        Runnable task = () -> {
            if (CurrentWave.isWorkerThread()) {
                await(callerDone);
                workerQueued.set(true);
                CurrentWave.runAfterParallelWave(() ->
                        order.add("worker on " + (CurrentWave.isWorkerThread() ? "a worker" : "the caller")));
                workerDone.countDown();
                return;
            }

            try {
                callerInWave.set(CurrentWave.isParallelWaveCaller());
                CurrentWave.runAfterParallelWave(() -> {
                    order.add("first");
                    queuedInWave.set(CurrentWave.isParallelWaveCaller());
                    CurrentWave.runAfterParallelWave(() -> order.add("nested"));
                });
                CurrentWave.runAfterParallelWave(() -> order.add("second"));
                order.add("wave");
            } finally {
                callerDone.countDown();
            }
            await(workerDone);
        };
        try (WorkerPool pool = new WorkerPool(1)) {
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> pool.runWave(List.of(task, task)));
        }
        assertTrue(callerInWave.get(), "the wave caller was not marked during a parallel wave");
        assertTrue(workerQueued.get());
        assertFalse(queuedInWave.get(), "queued work ran before the wave finished");
        assertEquals(List.of("wave", "first", "nested", "second", "worker on the caller"), order);
        assertFalse(CurrentWave.isParallelWaveCaller());
    }

    @Test
    void queuedWorkFailureDoesNotHideAWaveFailure() {
        // The caller and the worker wait here for each other, so neither can take both tasks.
        CyclicBarrier bothTaken = new CyclicBarrier(2);
        Runnable task = () -> {
            await(bothTaken);
            if (!CurrentWave.isWorkerThread()) {
                CurrentWave.runAfterParallelWave(() -> {
                    throw new IllegalStateException("queued failure");
                });
                throw new IllegalStateException("wave failure");
            }
        };
        try (WorkerPool pool = new WorkerPool(1)) {
            RuntimeException failure = assertThrows(RuntimeException.class, () -> pool.runWave(List.of(task, task)));
            assertEquals("wave failure", failure.getCause().getMessage());
            assertEquals(1, failure.getSuppressed().length);
            assertEquals("queued failure", failure.getSuppressed()[0].getMessage());

            // State resets: the next wave and queue behave normally.
            AtomicBoolean ran = new AtomicBoolean();
            CurrentWave.runAfterParallelWave(() -> ran.set(true));
            assertTrue(ran.get());
        }
    }

    @Test
    void fanOutWakesEveryHelperWhenSomeAreParkedAndSomeSpinning() {
        int threads = 8;
        try (WorkerPool pool = steadyPool(threads)) {
            parkAll(pool, threads);
            // Nothing ran last tick: nothing is woken in advance.
            pool.tickStarted();
            assertTrue(IntStream.range(0, threads).allMatch(pool::isParked));

            // A small wave wakes only the lowest-numbered workers; the caller unparks two, they wake the third.
            assertEquals(participants(Thread.currentThread(), 3), gatedWave(pool, 4));
            assertCallerStartedFanOut(pool, WorkerPool.CALLER_WAKES);
            assertTrue(IntStream.range(0, 3).noneMatch(pool::isParked),
                    "participants went back to parking while spinning for a minute");
            assertTrue(IntStream.range(3, threads).allMatch(pool::isParked),
                    "a worker outside the small wave was woken");

            // Three spinning, five parked: every one of them must join.
            assertEquals(participants(Thread.currentThread(), threads), gatedWave(pool, threads + 1));
            assertTrue(pool.lastCallerUnparks() <= WorkerPool.CALLER_WAKES,
                    "the caller woke " + pool.lastCallerUnparks() + " workers itself");
        }
    }

    /** Spins for a minute in every state but after a tick with slack, so parking happens only when a test asks. */
    private static WorkerPool steadyPool(int threads) {
        return new WorkerPool(threads, new SpinPolicy(MINUTE, MINUTE), WorkerPool.CALLER_WAKES);
    }

    /** Ends a tick with an hour of slack, more than any spin: idle workers park at once. */
    private static void parkAll(WorkerPool pool, int threads) {
        pool.tickEnded(HOUR, false);
        awaitCondition("workers did not park after a tick with slack",
                () -> IntStream.range(0, threads).allMatch(pool::isParked));
    }

    /**
     * Runs {@code count} tasks that each wait until all have started, and returns the names of the threads they ran on:
     * the wave completes only if {@code count} distinct threads join it, so a worker that is never woken fails it
     * within the gate's timeout.
     */
    private static Set<String> gatedWave(WorkerPool pool, int count) {
        CountDownLatch started = new CountDownLatch(count);
        Set<String> participants = ConcurrentHashMap.newKeySet();
        pool.runWave(Collections.nCopies(count, () -> {
            participants.add(Thread.currentThread().getName());
            started.countDown();
            await(started, () -> "only " + (count - started.getCount()) + " of " + count + " participants joined");
        }));
        return participants;
    }

    /** The names of a wave's caller and of the workers that help it, always the pool's first. */
    private static Set<String> participants(Thread caller, int helpers) {
        Set<String> names = new HashSet<>();
        names.add(caller.getName());
        for (int i = 1; i <= helpers; i++) {
            names.add("Vanadium-Worker-" + i);
        }
        return names;
    }

    /**
     * The caller unparked at least the first parked helper and at most {@code limit}. It shares the wake cursor with
     * the helpers it wakes, so a helper that starts before the caller's next unpark can take the rest: the exact count
     * depends on timing (seen with fewer processors than threads).
     */
    private static void assertCallerStartedFanOut(WorkerPool pool, int limit) {
        int unparks = pool.lastCallerUnparks();
        assertTrue(unparks >= 1 && unparks <= limit,
                "the caller unparked " + unparks + " workers itself, expected 1.." + limit);
    }

    @Test
    void fanOutWakesAFullyParkedPoolRepeatedly() {
        int threads = 12;
        try (WorkerPool pool = steadyPool(threads)) {
            for (int round = 0; round < 5; round++) {
                parkAll(pool, threads);
                assertEquals(participants(Thread.currentThread(), threads), gatedWave(pool, threads + 1));
                assertCallerStartedFanOut(pool, WorkerPool.CALLER_WAKES);
            }
        }
    }

    @Test
    void parkedWorkersOutsideAWaveDoNotStartAFanOut() {
        try (WorkerPool pool = steadyPool(8)) {
            parkAll(pool, 8);
            // Back to spinning between waves; nothing ran last tick, so nobody is woken.
            pool.tickStarted();
            gatedWave(pool, 4);
            assertTrue(pool.lastFanOut());
            // Workers 0..2 spin, 3..7 stay parked: a wave on 0..2 alone needs no wake-up at all.
            assertEquals(participants(Thread.currentThread(), 3), gatedWave(pool, 4));
            assertFalse(pool.lastFanOut(), "parked workers outside the wave started a fan-out");
            gatedWave(pool, 5);
            assertTrue(pool.lastFanOut(), "a parked helper did not start a fan-out");
        }
    }

    @Test
    void spinningPoolNeedsNoWakeUps() {
        try (WorkerPool pool = steadyPool(4)) {
            gatedWave(pool, 5);
            assertEquals(participants(Thread.currentThread(), 4), gatedWave(pool, 5));
            assertEquals(0, pool.lastCallerUnparks());
        }
    }

    @Test
    void waveReachesAWorkerPausedBeforeAnnouncingItsPark() throws Exception {
        checkParkRace(WorkerPool.ParkPoint.BEFORE_ANNOUNCE, 1);
    }

    @Test
    void waveReachesAWorkerPausedBeforeRecheckingForWork() throws Exception {
        checkParkRace(WorkerPool.ParkPoint.BEFORE_RECHECK, 1);
    }

    @Test
    void waveReachesAWorkerPausedJustBeforeParking() throws Exception {
        checkParkRace(WorkerPool.ParkPoint.BEFORE_PARK, 1);
    }

    @Test
    void fanOutReachesAWorkerPausedBeforeAnnouncingItsPark() throws Exception {
        checkParkRace(WorkerPool.ParkPoint.BEFORE_ANNOUNCE, 4);
    }

    @Test
    void fanOutReachesAWorkerPausedBeforeRecheckingForWork() throws Exception {
        checkParkRace(WorkerPool.ParkPoint.BEFORE_RECHECK, 4);
    }

    @Test
    void fanOutReachesAWorkerPausedJustBeforeParking() throws Exception {
        checkParkRace(WorkerPool.ParkPoint.BEFORE_PARK, 4);
    }

    /**
     * Holds the last worker at {@code point} on its way to parking while a wave is published and every other
     * participant (with {@code threads} above 1, the other workers parked first, so a helper wakes it, not the caller)
     * has started, then lets it go: it must still join the wave.
     */
    private static void checkParkRace(WorkerPool.ParkPoint point, int threads) throws Exception {
        int target = threads - 1;
        AtomicBoolean armed = new AtomicBoolean(true);
        CountDownLatch reached = new CountDownLatch(1);
        AtomicBoolean release = new AtomicBoolean();
        CountDownLatch started = new CountDownLatch(threads + 1);
        Set<String> joined = ConcurrentHashMap.newKeySet();
        AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();
        WorkerPool pool = steadyPool(threads);

        Thread caller = new Thread(() -> {
            try {
                pool.runWave(Collections.nCopies(threads + 1, () -> {
                    joined.add(Thread.currentThread().getName());
                    started.countDown();
                    await(started, "the paused worker never joined");
                }));
            } catch (Throwable t) {
                failure.set(t);
            }
        });

        try {
            pool.setParkHook((worker, at) -> {
                if (worker == target && at == point && armed.compareAndSet(true, false)) {
                    reached.countDown();
                    // Spin, never park: a park here would consume the wake-up's permit, which production never does.
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                    while (!release.get() && System.nanoTime() < deadline) {
                        Thread.onSpinWait();
                    }
                }
            });

            pool.tickEnded(HOUR, false);
            await(reached);
            awaitCondition("other workers did not park",
                    () -> IntStream.range(0, target).allMatch(pool::isParked));
            caller.start();
            // Everyone but the paused worker is inside a task: the wave and all its wake-ups have been issued.
            awaitCondition("the other participants did not start", () -> started.getCount() == 1);
            release.set(true);
            assertTrue(caller.join(Duration.ofSeconds(10)), "wave did not finish");
            assertNull(failure.get());
            assertEquals(participants(caller, threads), joined);
            // Workers count themselves before rechecking, so only a worker paused before that is skipped.
            if (point == WorkerPool.ParkPoint.BEFORE_ANNOUNCE && threads == 1) {
                assertEquals(0, pool.lastCallerUnparks());
            } else {
                assertCallerStartedFanOut(pool, Math.min(threads, WorkerPool.CALLER_WAKES));
            }
        } finally {
            release.set(true);
            caller.join(5000);
            pool.close();
        }
    }

    @Test
    void workersParkAtOnceWhenATickEndsWithSlack() {
        try (WorkerPool pool = steadyPool(4)) {
            gatedWave(pool, 5);
            assertTrue(IntStream.range(0, 4).noneMatch(pool::isParked));
            // Behind: the next tick is due now, keep spinning.
            pool.tickEnded(-1, false);
            // Sprinting: likewise.
            pool.tickEnded(10_000_000, true);
            assertFalse(awaitConditionFor(200, () -> IntStream.range(0, 4).anyMatch(pool::isParked)),
                    "a worker parked under pressure");
            parkAll(pool, 4);
        }
    }

    @Test
    void tickStartWakesTheWorkersTheLastTickUsed() {
        int threads = 6;
        try (WorkerPool pool = steadyPool(threads)) {
            pool.tickStarted();
            // Two helpers.
            gatedWave(pool, 3);
            parkAll(pool, threads);
            pool.tickStarted();
            awaitCondition("the workers of the last tick were not woken",
                    () -> IntStream.range(0, 2).noneMatch(pool::isParked));
            assertTrue(IntStream.range(2, threads).allMatch(pool::isParked),
                    "a worker the last tick did not use was woken");
            // That tick ran nothing, so the next start wakes nobody.
            parkAll(pool, threads);
            pool.tickStarted();
            assertFalse(awaitConditionFor(200, () -> !IntStream.range(0, threads).allMatch(pool::isParked)),
                    "an idle tick woke workers");
        }
    }

    @Test
    void aPausedServerWakesNothingBetweenTicks() {
        int threads = 4;
        for (IdleWorkers mode : IdleWorkers.values()) {
            // A 20 ms gap is slack against a 2 ms spin. Hot workers spin through it, then park: the next tick never
            // comes (pause-when-empty fires no tick events), and only its start would wake anyone.
            try (WorkerPool pool = tickingPool(threads, 2_000_000)) {
                pool.configureIdle(mode);
                AtomicIntegerArray parks = new AtomicIntegerArray(threads);
                pool.setParkHook((worker, at) -> {
                    if (at == WorkerPool.ParkPoint.BEFORE_ANNOUNCE) {
                        parks.incrementAndGet(worker);
                    }
                });
                tick(pool, threads, 20_000_000);
                awaitCondition(mode + " workers kept spinning with no tick",
                        () -> IntStream.range(0, threads).allMatch(pool::isParked));

                int[] parksBefore = IntStream.range(0, threads).map(parks::get).toArray();
                assertFalse(awaitConditionFor(200, () -> IntStream.range(0, threads)
                                .anyMatch(worker -> parks.get(worker) != parksBefore[worker]
                                        || !pool.isParked(worker))),
                        "something woke while no ticks ran in " + mode);
            }
        }
    }

    /**
     * Like {@link #steadyPool}, for every mode: hot workers, too, spin a minute between waves of a tick. The gap until
     * the next tick is slack when it is at least {@code longSpinNanos}.
     */
    private static WorkerPool tickingPool(int threads, long longSpinNanos) {
        SpinPolicy spin = new SpinPolicy(longSpinNanos, MINUTE, MINUTE, 10_000_000);
        return new WorkerPool(threads, spin, WorkerPool.CALLER_WAKES);
    }

    /** One tick whose widest wave had this many helpers, with this gap until the next one. */
    private static void tick(WorkerPool pool, int helpers, long gapNanos) {
        pool.tickStarted();
        if (helpers > 0) {
            gatedWave(pool, helpers + 1);
        }
        pool.tickEnded(gapNanos, false);
    }

    @Test
    void hotSpinsThroughTheGapAndLeanParks() {
        int threads = 4;
        try (WorkerPool pool = tickingPool(threads, MINUTE)) {
            pool.configureIdle(IdleWorkers.HOT);
            tick(pool, threads, HOUR);
            assertFalse(awaitConditionFor(200, () -> IntStream.range(0, threads).anyMatch(pool::isParked)),
                    "a hot worker parked between ticks");
            pool.tickStarted();
            assertEquals(participants(Thread.currentThread(), threads), gatedWave(pool, threads + 1));
            assertFalse(pool.lastFanOut());

            // A tick without parallel work (a frozen server) keeps nobody spinning.
            pool.tickEnded(HOUR, false);
            tick(pool, 0, HOUR);
            awaitCondition("hot workers spun through a gap after a tick with no parallel work",
                    () -> IntStream.range(0, threads).allMatch(pool::isParked));
        }

        try (WorkerPool pool = tickingPool(threads, MINUTE)) {
            pool.configureIdle(IdleWorkers.LEAN);
            tick(pool, threads, HOUR);
            awaitCondition("lean workers did not park when the tick ended",
                    () -> IntStream.range(0, threads).allMatch(pool::isParked));
            // The tick start wakes them.
            pool.tickStarted();
            awaitCondition("the tick start did not wake the last tick's workers",
                    () -> IntStream.range(0, threads).noneMatch(pool::isParked));
        }
    }

    @Test
    void configurationSwitchesModesFromTheNextTickEvent() {
        int threads = 3;
        List<IdleWorkers> modes = List.of(
                IdleWorkers.LEAN, IdleWorkers.HOT, IdleWorkers.BALANCED, IdleWorkers.HOT, IdleWorkers.LEAN);
        try (WorkerPool pool = tickingPool(threads, MINUTE)) {
            assertEquals(IdleWorkers.BALANCED, pool.idleWorkers());
            for (IdleWorkers mode : modes) {
                pool.configureIdle(mode);
                assertEquals(mode, pool.idleWorkers());
                tick(pool, threads, HOUR);
                if (mode == IdleWorkers.HOT) {
                    assertFalse(awaitConditionFor(200, () -> IntStream.range(0, threads).anyMatch(pool::isParked)),
                            "a hot worker parked between ticks");
                    assertEquals(Long.MAX_VALUE, pool.serverSpinNanos());
                } else {
                    awaitCondition(mode + " workers did not park when the tick ended",
                            () -> IntStream.range(0, threads).allMatch(pool::isParked));
                    assertEquals(mode == IdleWorkers.BALANCED ? Long.MAX_VALUE : 0, pool.serverSpinNanos());
                }
            }
        }
    }

    @Test
    void cappedWaveRunsInlineOrOnTheLowestWorkers() {
        try (WorkerPool pool = steadyPool(4)) {
            Set<Thread> ran = ConcurrentHashMap.newKeySet();
            AtomicBoolean parallel = new AtomicBoolean();
            pool.runWave(Collections.nCopies(50, () -> {
                ran.add(Thread.currentThread());
                parallel.compareAndSet(false, CurrentWave.isParallelWaveCaller());
            }), null, 1, null);
            assertEquals(Set.of(Thread.currentThread()), ran, "a one-participant wave left the caller");
            assertFalse(parallel.get(),
                    "tasks run inline as on the server thread: nothing is queued for after the wave");

            CountDownLatch started = new CountDownLatch(2);
            Set<String> names = ConcurrentHashMap.newKeySet();
            pool.runWave(Collections.nCopies(8, () -> {
                names.add(Thread.currentThread().getName());
                started.countDown();
                await(started);
            }), null, 2, null);
            assertEquals(participants(Thread.currentThread(), 1), names);
        }
    }

    @Test
    void runWaveReportsBusyTime() {
        try (WorkerPool pool = new WorkerPool(2)) {
            long busyNanos = pool.runWave(Collections.nCopies(3, () -> sleep(5)));
            assertTrue(busyNanos >= 15_000_000, "busy time " + busyNanos + " below the tasks' sleep");
        }
    }

    /** One participant owns every home: phase by phase, homes in order, each cell from its front. */
    @Test
    void aLoneCallerRunsAHomedWaveInLayoutOrder() {
        List<Integer> ran = new ArrayList<>();
        // Two phases over two homes: cells [0,2) [2,5) | [5,6) [6,9).
        WaveHomes homes = new WaveHomes(2);
        layOut(homes, 2, 0, 2, 5, 6, 9);
        try (WorkerPool pool = new WorkerPool(2)) {
            pool.runWave(tasks(9, ran::add), null, 1, homes);
            assertEquals(List.of(0, 1, 2, 3, 4, 5, 6, 7, 8), ran);
        }
    }

    /** @param starts the first task of every cell, phase by phase, then the list's end */
    private static void layOut(WaveHomes homes, int phases, int... starts) {
        int count = homes.homes();
        homes.reset(phases, count);
        for (int cell = 0; cell < starts.length; cell++) {
            homes.set(cell / count, cell % count, starts[cell]);
        }
    }

    /**
     * Each slot runs its own home: the caller (slot 0) home 0, worker i home i + 1. Every task waits at a barrier of
     * all participants, and a participant takes its own home's next task before anything else, so no task can be stolen
     * before every participant holds one of its own.
     */
    @Test
    void eachParticipantRunsItsOwnHomeFirst() {
        String caller = Thread.currentThread().getName();
        String[] owners = {caller, caller, "Vanadium-Worker-1", "Vanadium-Worker-1",
                "Vanadium-Worker-2", "Vanadium-Worker-2"};
        for (int round = 0; round < 20; round++) {
            CyclicBarrier barrier = new CyclicBarrier(3);
            String[] ranOn = new String[6];
            WaveHomes homes = new WaveHomes(3);
            layOut(homes, 1, 0, 2, 4, 6);
            try (WorkerPool pool = new WorkerPool(2)) {
                pool.runWave(tasks(6, i -> {
                    ranOn[i] = Thread.currentThread().getName();
                    await(barrier);
                }), null, 3, homes);
                assertArrayEquals(owners, ranOn);
            }
        }
    }

    /**
     * Homed waves of every shape run each task exactly once, with stealing, fewer participants than homes and reuse of
     * the layout.
     */
    @Test
    void homedWavesRunEveryTaskOnce() {
        Random random = new Random(42);
        WaveHomes homes = new WaveHomes(6);
        try (WorkerPool pool = new WorkerPool(5)) {
            for (int wave = 0; wave < 300; wave++) {
                int phases = 1 + random.nextInt(4);
                int count = random.nextInt(200);
                // Random cell boundaries, some cells empty.
                int[] starts = new int[phases * 6 + 1];
                for (int cell = 1; cell < phases * 6; cell++) {
                    starts[cell] = random.nextInt(count + 1);
                }
                starts[phases * 6] = count;
                Arrays.sort(starts);
                layOut(homes, phases, starts);

                AtomicIntegerArray visits = new AtomicIntegerArray(count);
                pool.runWave(tasks(count, i -> {
                    visits.incrementAndGet(i);
                    if (i % 7 == 0) {
                        LockSupport.parkNanos(20_000);
                    }
                }), null, 1 + wave % 7, homes);
                assertEachRanOnce(visits, "wave " + wave);
            }
        }
    }

    /** A homed wave runs every task even when some throw, then reports the first failure, as a list-order wave does. */
    @Test
    void homedWavesRunEveryTaskThenFail() {
        AtomicIntegerArray visits = new AtomicIntegerArray(40);
        List<Runnable> tasks = tasks(40, i -> {
            visits.incrementAndGet(i);
            if (i % 9 == 4) {
                throw new IllegalStateException("task " + i);
            }
        });
        WaveHomes homes = new WaveHomes(4);
        layOut(homes, 2, 0, 5, 10, 15, 20, 25, 30, 35, 40);
        try (WorkerPool pool = new WorkerPool(3)) {
            RuntimeException failure = assertThrows(RuntimeException.class, () -> pool.runWave(tasks, null, 4, homes));
            assertInstanceOf(IllegalStateException.class, failure.getCause());
            assertEachRanOnce(visits, "the failed wave");
        }
    }
}
