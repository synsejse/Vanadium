package com.synsenetwork.vanadium.concurrent;

import it.unimi.dsi.fastutil.HashCommon;

import java.util.Arrays;
import java.util.concurrent.locks.ReentrantLock;

/**
 * A fixed array of locks indexed by a hashed long key, so operations on unrelated keys proceed in parallel while
 * operations sharing a key (or a stripe) serialize. The two stripes of a pair of keys are taken in index order, so
 * callers in opposite order cannot deadlock.
 *
 * <p>Holders run for microseconds, while waking a parked thread can take hundreds of them, so a waiter spins before it
 * parks.
 */
public final class StripedLocks {
    /** About the length of one section crossing on the Xeon VM; then park. */
    private static final int DEFAULT_SPINS = 1_000;

    private final ReentrantLock[] locks;
    private final int spins;

    /** @param stripes number of locks, a positive power of two */
    public StripedLocks(int stripes) {
        this(stripes, DEFAULT_SPINS);
    }

    StripedLocks(int stripes, int spins) {
        if (Integer.bitCount(stripes) != 1 || stripes < 0) {
            throw new IllegalArgumentException("stripes must be a positive power of two (got " + stripes + ")");
        }

        this.locks = new ReentrantLock[stripes];
        Arrays.setAll(this.locks, _ -> new ReentrantLock());
        this.spins = spins;
    }

    int stripeIndex(long key) {
        return (int) HashCommon.mix(key) & (this.locks.length - 1);
    }

    /** Whether the current thread holds {@code key}'s stripe; for tests. */
    boolean isHeldByCurrentThread(long key) {
        return this.locks[this.stripeIndex(key)].isHeldByCurrentThread();
    }

    public void runLocked(long key, Runnable action) {
        ReentrantLock lock = this.locks[this.stripeIndex(key)];
        this.acquire(lock);
        try {
            action.run();
        } finally {
            lock.unlock();
        }
    }

    /** Takes both keys' stripes (once when they share one); release with {@link #unlock} and the same keys. */
    public void lock(long keyA, long keyB) {
        int a = this.stripeIndex(keyA);
        int b = this.stripeIndex(keyB);
        this.acquire(this.locks[Math.min(a, b)]);
        if (a != b) {
            this.acquire(this.locks[Math.max(a, b)]);
        }
    }

    public void unlock(long keyA, long keyB) {
        int a = this.stripeIndex(keyA);
        int b = this.stripeIndex(keyB);
        this.locks[a].unlock();
        if (a != b) {
            this.locks[b].unlock();
        }
    }

    private void acquire(ReentrantLock lock) {
        if (lock.tryLock()) {
            return;
        }

        for (int i = 0; i < this.spins; i++) {
            Thread.onSpinWait();
            if (!lock.isLocked() && lock.tryLock()) {
                return;
            }
        }
        lock.lock();
    }
}
