package com.synsenetwork.vanadium.concurrent;

import com.synsenetwork.vanadium.live.Threads;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static com.synsenetwork.vanadium.live.Threads.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class StripedLocksTest {
    /** Counts what ran under a lock; plain, so only correct if the locks really exclude. */
    private int runs;

    @Test
    void runsTheAction() {
        StripedLocks locks = new StripedLocks(64);
        runLocked(locks, 123, 123, () -> this.runs++);
        runLocked(locks, 123, 456, () -> this.runs++);
        assertEquals(2, this.runs);
    }

    private static void runLocked(StripedLocks locks, long keyA, long keyB, Runnable action) {
        locks.lock(keyA, keyB);
        try {
            action.run();
        } finally {
            locks.unlock(keyA, keyB);
        }
    }

    @Test
    void sameKeyPairDoesNotSelfDeadlock() {
        // Identical keys have the same stripe, which must be locked once.
        runLocked(new StripedLocks(64), 42, 42, () -> this.runs++);
        assertEquals(1, this.runs);
    }

    @Test
    void stripeCountMustBePowerOfTwo() {
        assertThrows(IllegalArgumentException.class, () -> new StripedLocks(48));
        assertThrows(IllegalArgumentException.class, () -> new StripedLocks(0));
    }

    @Test
    void mutualExclusionOnSameKey() {
        StripedLocks locks = new StripedLocks(64);
        int threads = 8;
        int perThread = 20_000;
        Threads.runTogether(threads, Duration.ofSeconds(20), _ -> {
            for (int i = 0; i < perThread; i++) {
                runLocked(locks, 7, 7, () -> this.runs++);
            }
        });
        assertEquals(threads * perThread, this.runs);
    }

    /** Two threads acquiring the same pair in opposite orders must not deadlock (ordered acquisition). */
    @Test
    void crossOrderPairsDoNotDeadlock() {
        StripedLocks locks = new StripedLocks(64);
        long a = 0;
        long b = keyOnAnotherStripe(locks, a);
        Threads.runTogether(2, Duration.ofSeconds(20), thread -> {
            long first = thread == 0 ? a : b;
            long second = thread == 0 ? b : a;
            for (int i = 0; i < 50_000; i++) {
                locks.lock(first, second);
                locks.unlock(first, second);
            }
        });
    }

    private static long keyOnAnotherStripe(StripedLocks locks, long key) {
        long other = 1;
        while (locks.stripeIndex(other) == locks.stripeIndex(key)) {
            other++;
        }
        return other;
    }

    @Test
    void explicitPairLockHoldsBothStripesUntilUnlocked() {
        StripedLocks locks = new StripedLocks(64);
        long a = 0;
        long b = keyOnAnotherStripe(locks, a);
        locks.lock(a, b);
        assertTrue(locks.isHeldByCurrentThread(a) && locks.isHeldByCurrentThread(b));
        locks.unlock(a, b);
        assertFalse(locks.isHeldByCurrentThread(a) || locks.isHeldByCurrentThread(b));

        // Two keys on one stripe take it once, so one unlock releases it.
        long c = 1;
        while (locks.stripeIndex(c) != locks.stripeIndex(a)) {
            c++;
        }
        locks.lock(a, c);
        locks.unlock(a, c);
        assertFalse(locks.isHeldByCurrentThread(a), "a shared stripe was taken twice");
    }

    /** A waiter that outlasts its spins parks, and still gets the stripe once the holder lets go. */
    @Test
    void waiterGetsTheStripeAfterSpinningAndParking() throws Exception {
        for (int spins : new int[]{0, 10, 100_000}) {
            StripedLocks locks = new StripedLocks(64, spins);
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch starting = new CountDownLatch(1);
            locks.lock(5, 6);
            Thread waiter = new Thread(() -> {
                starting.countDown();
                runLocked(locks, 6, 6, entered::countDown);
            });
            waiter.start();
            await(starting);
            // Bounded negative check: the waiter must not get in while the pair is held.
            assertFalse(entered.await(50, TimeUnit.MILLISECONDS), "entered a held stripe (spins=" + spins + ")");
            locks.unlock(5, 6);
            await(entered, "waiter never got the stripe (spins=" + spins + ")");
            Threads.join(waiter, Duration.ofSeconds(10));
        }
    }

    /** Crossings between overlapping key pairs from many threads stay exclusive and finish. */
    @Test
    void overlappingPairsExcludeEachOther() {
        StripedLocks locks = new StripedLocks(64, 50);
        int threads = 8;
        int perThread = 5_000;
        Threads.runTogether(threads, Duration.ofSeconds(30), thread -> {
            for (int i = 0; i < perThread; i++) {
                // Every pair includes key 0, so all of them exclude each other.
                if ((thread + i) % 2 == 0) {
                    runLocked(locks, 0, thread + 1, () -> this.runs++);
                } else {
                    runLocked(locks, thread + 1, 0, () -> this.runs++);
                }
            }
        });
        assertEquals(threads * perThread, this.runs);
    }
}
