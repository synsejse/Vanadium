package com.synsenetwork.vanadium.tick;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;

import static com.synsenetwork.vanadium.live.Threads.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class RegionWaveTest {
    /** The two kinds of wave. */
    private enum Policy { DATAFLOW, CLAIMING }

    @Test
    void independentRegionRunsWhileAConflictingRegionIsHeld() {
        for (Policy policy : Policy.values()) {
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            AtomicInteger active = new AtomicInteger();
            AtomicInteger completed = new AtomicInteger();
            Runnable conflicting = () -> {
                assertEquals(0, active.getAndIncrement(), "conflicting regions overlapped");
                try {
                    entered.countDown();
                    await(release, "independent work did not release the gate");
                    completed.incrementAndGet();
                } finally {
                    active.decrementAndGet();
                }
            };
            Runnable independent = () -> {
                try {
                    await(entered, "conflicting work did not start");
                    completed.incrementAndGet();
                } finally {
                    release.countDown();
                }
            };

            RegionWave wave = wave(policy, List.of(conflicting, conflicting, independent),
                    new int[]{0, 1, 2, 2}, new int[]{1, 0}, new int[]{0, 1, 0});
            try (WorkerPool pool = new WorkerPool(2)) {
                pool.runWave(wave.participants(3));
                assertNull(wave.failure());
            }
            assertEquals(3, completed.get());
        }
    }

    private static RegionWave wave(Policy policy, List<Runnable> work, int[] neighborStart, int[] neighbors,
                                   int[] colours) {
        return wave(policy, work, neighborStart, neighbors, colours, new long[work.size()]);
    }

    /** The arrays are what a {@link RegionGrid} hands on; only the dataflow wave needs the colours. */
    private static RegionWave wave(Policy policy, List<Runnable> work, int[] neighborStart, int[] neighbors,
                                   int[] colours, long[] durations) {
        if (policy == Policy.CLAIMING) {
            return new ClaimWave(work, neighborStart, neighbors, durations);
        }

        DataflowWave wave = new DataflowWave();
        wave.plan(work.size(), neighborStart, neighbors, colours);
        wave.reset(work, durations);
        return wave;
    }

    @Test
    void failureStillReleasesConflictsAndCompletesTheWave() {
        for (Policy policy : Policy.values()) {
            IllegalStateException boom = new IllegalStateException("region failed");
            Runnable failing = () -> {
                throw boom;
            };
            AtomicInteger completed = new AtomicInteger();

            RegionWave wave = wave(policy, List.of(failing, completed::incrementAndGet, completed::incrementAndGet),
                    new int[]{0, 1, 3, 4}, new int[]{1, 0, 2, 1}, new int[]{0, 1, 0});
            try (WorkerPool pool = new WorkerPool(2)) {
                pool.runWave(wave.participants(3));
                assertSame(boom, wave.failure());
            }
            assertEquals(2, completed.get(), "failure left another region unfinished");
        }
    }

    /**
     * 12 regions in a dense clique/chain with 12 participants forces repeated parking, selective wakes, and early
     * NO_PENDING exits ({@link ClaimWave}) while verifying exact conflict exclusion on both policies.
     */
    @Test
    void oversubscribedConflictChainParksWakesAndPreservesExclusion() {
        int count = 12;
        List<List<Integer>> conflicts = cliqueAndChain(count);
        int[] neighbors = conflicts.stream().flatMap(List::stream).mapToInt(Integer::intValue).toArray();
        int[] neighborStart = new int[count + 1];
        int[] colours = new int[count];
        for (int i = 0; i < count; i++) {
            neighborStart[i + 1] = neighborStart[i] + conflicts.get(i).size();
            colours[i] = i < 6 ? i : (i & 1) + 6;
        }

        AtomicIntegerArray active = new AtomicIntegerArray(count);
        AtomicIntegerArray ran = new AtomicIntegerArray(count);
        List<Runnable> work = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            int region = i;
            work.add(() -> {
                assertEquals(0, active.getAndIncrement(region), "region " + region + " ran twice concurrently");
                for (int neighbor : conflicts.get(region)) {
                    assertEquals(0, active.get(neighbor),
                            "conflicting regions " + region + " and " + neighbor + " overlapped");
                }
                // Long enough for participants without a region to stop spinning and park.
                sleepOneMillisecond();
                ran.incrementAndGet(region);
                active.decrementAndGet(region);
            });
        }

        for (Policy policy : Policy.values()) {
            try (WorkerPool pool = new WorkerPool(11)) {
                for (int round = 0; round < 5; round++) {
                    for (int i = 0; i < count; i++) {
                        ran.set(i, 0);
                    }
                    RegionWave wave = wave(policy, work, neighborStart, neighbors, colours);
                    pool.runWave(wave.participants(12));
                    assertNull(wave.failure());
                    for (int i = 0; i < count; i++) {
                        assertEquals(1, ran.get(i), "region " + i + " ran " + ran.get(i) + " times");
                    }
                }
            }
        }
    }

    /** Regions 0 to 5 all conflict with each other, and from 5 on each does with the next one. */
    private static List<List<Integer>> cliqueAndChain(int count) {
        List<List<Integer>> conflicts = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            conflicts.add(new ArrayList<>());
        }
        for (int i = 0; i < 6; i++) {
            for (int j = 0; j < 6; j++) {
                if (i != j) {
                    conflicts.get(i).add(j);
                }
            }
        }
        for (int i = 5; i < count - 1; i++) {
            conflicts.get(i).add(i + 1);
            conflicts.get(i + 1).add(i);
        }
        return conflicts;
    }

    private static void sleepOneMillisecond() {
        try {
            Thread.sleep(1);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A region takes long when the system has suspended its thread, which then needs a processor of one that waits. */
    @Test
    void aParticipantThatWaitsLongLeavesItsProcessor() throws Exception {
        for (Policy policy : Policy.values()) {
            List<Thread> threads = new ArrayList<>();
            AtomicInteger completed = new AtomicInteger();
            Runnable slow = () -> {
                Thread other = threads.get(threads.getFirst() == Thread.currentThread() ? 1 : 0);
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (other.getState() != Thread.State.WAITING) {
                    assertTrue(System.nanoTime() < deadline,
                            "the waiting participant is " + other.getState() + " (" + policy + ")");
                    sleepOneMillisecond();
                }
                completed.incrementAndGet();
            };

            RegionWave wave = wave(policy, List.of(slow, completed::incrementAndGet),
                    new int[]{0, 1, 2}, new int[]{1, 0}, new int[]{0, 1});
            for (Runnable participant : wave.participants(2)) {
                threads.add(new Thread(participant));
            }
            for (Thread thread : threads) {
                thread.start();
            }
            for (Thread thread : threads) {
                assertTrue(thread.join(Duration.ofSeconds(10)), "a participant was never woken (" + policy + ")");
            }
            assertNull(wave.failure());
            assertEquals(2, completed.get());
        }
    }

    @Test
    void interruptedCallerStillCompletesWaveAndPreservesInterruptFlag() {
        for (Policy policy : Policy.values()) {
            AtomicInteger completed = new AtomicInteger();
            RegionWave wave = chainOfFour(policy, () -> {
                spin(TimeUnit.MILLISECONDS.toNanos(2));
                completed.incrementAndGet();
            }, new long[4]);
            try (WorkerPool pool = new WorkerPool(3)) {
                Thread.currentThread().interrupt();
                try {
                    pool.runWave(wave.participants(4));
                    assertNull(wave.failure());
                    assertTrue(Thread.currentThread().isInterrupted(), "caller interrupt flag was lost");
                } finally {
                    Thread.interrupted();
                }
            }
            assertEquals(4, completed.get());
            assertFalse(Thread.currentThread().isInterrupted());
        }
    }

    private static void spin(long nanos) {
        long end = System.nanoTime() + nanos;
        while (System.nanoTime() < end) {
            Thread.onSpinWait();
        }
    }

    /** Four regions that do the same, each in conflict with the next one. */
    private static RegionWave chainOfFour(Policy policy, Runnable region, long[] durations) {
        return wave(policy, Collections.nCopies(4, region),
                new int[]{0, 1, 3, 5, 6}, new int[]{1, 0, 2, 1, 3, 2}, new int[]{0, 1, 0, 1}, durations);
    }

    @Test
    void recordsPerRegionDurations() {
        for (Policy policy : Policy.values()) {
            long[] durations = new long[4];
            RegionWave wave = chainOfFour(policy, () -> spin(50_000), durations);
            try (WorkerPool pool = new WorkerPool(3)) {
                pool.runWave(wave.participants(4));
                assertNull(wave.failure());
            }
            for (int i = 0; i < durations.length; i++) {
                assertTrue(durations[i] > 0, "region " + i + " duration was not recorded (" + policy + ")");
            }
        }
    }
}
