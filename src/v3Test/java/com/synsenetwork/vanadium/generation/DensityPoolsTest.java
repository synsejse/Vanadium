package com.synsenetwork.vanadium.generation;

import com.synsenetwork.vanadium.live.Threads;
import net.minecraft.world.level.levelgen.densityfunction.DensityBufferPool;
import net.minecraft.world.level.levelgen.densityfunction.ScopedDensityBuffer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Minecraft's classes are as vanilla has them here. Whether the mixin leads to this class is for the live suite. */
@Timeout(120)
final class DensityPoolsTest {
    private static final Duration LIMIT = Duration.ofSeconds(90);
    private static final int ROUNDS = 2_000;

    /** Does something the first time that a collection has it, which is when other threads can get in between. */
    private static final class InterruptedPool extends DensityBufferPool {
        private final Runnable meanwhile;
        private boolean interrupted;

        InterruptedPool(Runnable meanwhile) {
            super(DensityPools.MAX_BUFFER_AGE_TICKS);
            this.meanwhile = meanwhile;
            this.acquire(1).close();
        }

        @Override
        public void garbageCollect() {
            if (!this.interrupted) {
                this.interrupted = true;
                this.meanwhile.run();
            }
            super.garbageCollect();
        }
    }

    private final DensityPools pools = new DensityPools();

    /** With a buffer in it, as a chunk leaves it. */
    private static DensityBufferPool used() {
        DensityBufferPool pool = new DensityBufferPool(DensityPools.MAX_BUFFER_AGE_TICKS);
        pool.acquire(1).close();
        return pool;
    }

    private static Set<DensityBufferPool> identitySet() {
        return Collections.newSetFromMap(new IdentityHashMap<>());
    }

    /** Takes out so many, and fails if one comes twice. */
    private Set<DensityBufferPool> acquire(int count) {
        Set<DensityBufferPool> acquired = identitySet();
        for (int i = 0; i < count; i++) {
            assertTrue(acquired.add(this.pools.acquire()), "a pool was handed out twice");
        }
        return acquired;
    }

    @Test
    void aReleasedPoolIsUsedAgainWithItsBuffers() {
        DensityBufferPool pool = this.pools.acquire();
        ScopedDensityBuffer buffer = pool.acquire(100);
        buffer.close();
        assertNotSame(pool, this.pools.acquire());

        this.pools.release(pool);
        assertSame(pool, this.pools.acquire());
        assertSame(buffer, pool.acquire(100));
    }

    @Test
    void keepsNoMoreThanTheCapacity() {
        Set<DensityBufferPool> released = identitySet();
        for (int i = 0; i < DensityPools.CAPACITY + 4; i++) {
            DensityBufferPool pool = used();
            released.add(pool);
            this.pools.release(pool);
        }

        Set<DensityBufferPool> acquired = this.acquire(DensityPools.CAPACITY + 4);
        acquired.retainAll(released);
        assertEquals(DensityPools.CAPACITY, acquired.size());
    }

    /** Using a buffer makes it young again, and its pool goes with the last one. */
    @Test
    void dropsWhatStaysUnusedForTooLong() {
        DensityBufferPool pool = used();
        this.pools.release(pool);
        for (int round = 0; round < 2; round++) {
            for (int tick = 0; tick < DensityPools.MAX_BUFFER_AGE_TICKS; tick++) {
                this.pools.collectGarbage();
            }
            assertSame(pool, this.pools.acquire());
            assertFalse(pool.isEmpty());
            pool.acquire(1).close();
            this.pools.release(pool);
        }

        for (int tick = 0; tick <= DensityPools.MAX_BUFFER_AGE_TICKS; tick++) {
            this.pools.collectGarbage();
        }
        assertTrue(pool.isEmpty());
        assertNotSame(pool, this.pools.acquire());
    }

    /** As after a burst of chunks: while one pool is enough, a collection must not bring the others into use. */
    @Test
    void theOthersGrowOldWhileOneIsInUse() {
        Set<DensityBufferPool> idle = identitySet();
        for (int i = 0; i < DensityPools.CAPACITY; i++) {
            DensityBufferPool pool = used();
            idle.add(pool);
            this.pools.release(pool);
        }

        DensityBufferPool busy = this.pools.acquire();
        idle.remove(busy);
        for (int tick = 0; tick <= DensityPools.MAX_BUFFER_AGE_TICKS; tick++) {
            this.pools.collectGarbage();
            this.pools.release(busy);
            assertSame(busy, this.pools.acquire());
            busy.acquire(1).close();
        }
        for (DensityBufferPool pool : idle) {
            assertTrue(pool.isEmpty());
        }
    }

    /** The collection stands still in the first pool until another thread has borrowed what there is. */
    @Test
    void aCollectionHoldsUpNobodyAndSharesNoPool() {
        DensityBufferPool other = used();
        DensityBufferPool[] borrowed = new DensityBufferPool[2];
        DensityBufferPool collected = new InterruptedPool(() -> Threads.runTogether(1, LIMIT, index -> {
            borrowed[0] = this.pools.acquire();
            borrowed[1] = this.pools.acquire();
        }));
        this.pools.release(collected);
        this.pools.release(other);

        this.pools.collectGarbage();
        assertSame(other, borrowed[0]);
        assertNotSame(collected, borrowed[1]);
        assertSame(collected, this.pools.acquire());
    }

    /** Its place is taken when the collection brings a pool back, but another one is free. */
    @Test
    void aCollectedPoolFindsAnotherPlace() {
        DensityBufferPool released = used();
        DensityBufferPool collected = new InterruptedPool(
                () -> Threads.runTogether(1, LIMIT, index -> this.pools.release(released)));
        this.pools.release(collected);

        this.pools.collectGarbage();
        Set<DensityBufferPool> expected = identitySet();
        expected.add(released);
        expected.add(collected);
        assertEquals(expected, this.acquire(2));
    }

    /** All places are taken when the collection brings a pool back, so it goes, and none of the others does. */
    @Test
    void aCollectedPoolReplacesNoOther() {
        DensityBufferPool released = used();
        DensityBufferPool collected = new InterruptedPool(
                () -> Threads.runTogether(1, LIMIT, index -> this.pools.release(released)));
        Set<DensityBufferPool> expected = identitySet();
        expected.add(released);
        this.pools.release(collected);
        for (int i = 1; i < DensityPools.CAPACITY; i++) {
            DensityBufferPool pool = used();
            expected.add(pool);
            this.pools.release(pool);
        }

        this.pools.collectGarbage();
        assertEquals(expected, this.acquire(DensityPools.CAPACITY));
    }

    /**
     * Whoever fails to get a pool lost it to another borrower, so as many borrowers as pools get exactly those,
     * however they overlap. The same goes for the places when they bring them back.
     */
    @Test
    void borrowersThatMeetGetEveryPoolOnce() {
        int threads = 8;
        DensityBufferPool[] held = new DensityBufferPool[threads];
        Arrays.setAll(held, index -> used());
        Set<DensityBufferPool> expected = identitySet();
        expected.addAll(Arrays.asList(held));

        CyclicBarrier releasing = new CyclicBarrier(threads);
        CyclicBarrier acquiring = new CyclicBarrier(threads);
        CyclicBarrier checking = new CyclicBarrier(threads, () -> {
            Set<DensityBufferPool> acquired = identitySet();
            acquired.addAll(Arrays.asList(held));
            assertEquals(expected, acquired);
        });
        Threads.runTogether(threads, LIMIT, index -> {
            for (int round = 0; round < ROUNDS; round++) {
                Threads.await(releasing);
                this.pools.release(held[index]);
                Threads.await(acquiring);
                held[index] = this.pools.acquire();
                Threads.await(checking);
            }
        });
    }

    /** More threads than there are places bring their pools back together: every place is filled, and none twice. */
    @Test
    void releasesThatMeetFillEveryPlace() {
        int threads = DensityPools.CAPACITY + 4;
        DensityBufferPool[] released = new DensityBufferPool[threads];
        Arrays.setAll(released, index -> used());
        Threads.runTogether(threads, LIMIT, index -> this.pools.release(released[index]));

        Set<DensityBufferPool> acquired = this.acquire(threads);
        acquired.retainAll(Arrays.asList(released));
        assertEquals(DensityPools.CAPACITY, acquired.size());
    }

    /** Borrowers, more than there are places, and two collections, all without waiting for each other. */
    @Test
    void noPoolHasTwoOwners() {
        int borrowers = DensityPools.CAPACITY + 4;
        Set<DensityBufferPool> owned = ConcurrentHashMap.newKeySet();
        Threads.runTogether(borrowers + 2, LIMIT, index -> {
            for (int round = 0; round < ROUNDS; round++) {
                if (index >= borrowers) {
                    this.pools.collectGarbage();
                    continue;
                }

                DensityBufferPool pool = this.pools.acquire();
                assertTrue(owned.add(pool), "a pool was handed out twice");
                // Vanilla's pool is not thread-safe, and throws if two threads get the same buffer.
                try (ScopedDensityBuffer buffer = pool.acquire(16)) {
                    buffer.fill(index);
                    Thread.yield();
                    assertEquals(index, buffer.get(15));
                }
                owned.remove(pool);
                this.pools.release(pool);
            }
        });
        this.acquire(DensityPools.CAPACITY);
    }
}
