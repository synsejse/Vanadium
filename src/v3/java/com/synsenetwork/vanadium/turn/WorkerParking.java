package com.synsenetwork.vanadium.turn;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

/**
 * When a {@link TurnPool}'s workers sleep and who wakes them. No lock and no wake-up per signal: at most one worker is
 * woken at a time, and it wakes the next when it has found something and there is more.
 *
 * <p>A worker without work is a <em>searcher</em> until it finds some or parks. Nothing gets lost, because every step
 * is written before the other side's is read:
 * <ul>
 * <li>A signal sets the ready bit and then looks for searchers and parked workers. A searcher that parks announces that
 * first, and then looks at the ready bits once more.
 * <li>A signal that finds a searcher leaves it at that. The last searcher to find work looks for more after that.
 * <li>One parked worker is the <em>timekeeper</em>, and sleeps until the next timer. It announces until when and then
 * looks at the timers once more. Who adds a timer looks at that announcement afterwards.
 * </ul>
 */
final class WorkerParking {
    private static final int NOBODY = -1;

    private final TurnPool pool;
    private final TurnWorker[] workers;

    /** From the announcement of a park to the end of it, which the worker or who wakes it declares. */
    private final AtomicBits parked;
    private final AtomicInteger searchers = new AtomicInteger();
    private final AtomicInteger timekeeper = new AtomicInteger(NOBODY);

    /** Until when the timekeeper sleeps, in nanoseconds since the pool's start. In the past if there is none. */
    private volatile long sleepsUntil = Long.MIN_VALUE;

    WorkerParking(TurnPool pool, TurnWorker[] workers) {
        this.pool = pool;
        this.workers = workers;
        this.parked = new AtomicBits(workers.length);
    }

    /** After something became ready: wakes a worker for it, unless one is searching or none sleeps. */
    void wake(int preferred) {
        while (!this.parked.isEmpty() && this.searchers.get() == 0 && this.searchers.compareAndSet(0, 1)) {
            // It is a searcher from here on, so that nobody wakes another one.
            int woken = this.endPark(preferred);
            if (woken != NOBODY) {
                LockSupport.unpark(this.workers[woken]);
                return;
            }

            // Whoever was parked got up alone. Signals may have relied on the searcher there was not.
            if (this.searchers.decrementAndGet() != 0 || !this.pool.hasReady()) {
                return;
            }
        }
    }

    /** Ends the park of the preferred worker or another, and the timekeeper's last; returns which, or nobody. */
    private int endPark(int preferred) {
        int keeper = this.timekeeper.get();
        if (preferred != keeper && this.parked.clear(preferred)) {
            return preferred;
        }
        int size = this.workers.length;
        if (this.pool.isPlaced()) {
            // A busy home gives the turn to another worker on its node first. Step zero was the home itself.
            for (int step = 1; step < size; step++) {
                int worker = this.workers[preferred].searched(step);
                if (worker != keeper && this.parked.clear(worker)) {
                    return worker;
                }
            }
        } else {
            for (int worker = this.parked.next(0, size); worker >= 0; worker = this.parked.next(worker + 1, size)) {
                if (worker != keeper && this.parked.clear(worker)) {
                    return worker;
                }
            }
        }
        return keeper != NOBODY && this.parked.clear(keeper) ? keeper : NOBODY;
    }

    /** @param at when the timer's slot has to be looked at, in nanoseconds since the pool's start */
    void timerAdded(long at) {
        if (at < this.sleepsUntil) {
            int keeper = this.timekeeper.get();
            if (keeper != NOBODY) {
                LockSupport.unpark(this.workers[keeper]);
            }
        }
    }

    /** The calling worker found nothing at home. Only what it looks at after this counts as searched. */
    void beginSearch() {
        this.searchers.incrementAndGet();
    }

    /** The calling searcher has found something. */
    void endSearch(int worker) {
        if (this.searchers.decrementAndGet() != 0 || this.parked.isEmpty()) {
            return;
        }
        // Those who sleep need a timekeeper among them.
        if (this.timekeeper.get() == NOBODY || this.pool.hasReady()) {
            this.wake(worker);
        }
    }

    /** The calling searcher found nothing: sleeps until there may be something, and is a searcher again then. */
    void park(int worker) {
        this.parked.set(worker);
        this.searchers.decrementAndGet();

        boolean keeper = false;
        if (!this.pool.hasReady()) {
            keeper = this.timekeeper.compareAndSet(NOBODY, worker);
            while (this.parked.get(worker) && !this.pool.isClosed()) {
                if (!keeper) {
                    LockSupport.park(this);
                } else if (!this.sleepUntilTimer()) {
                    break;
                }
                // Otherwise an interrupt, which a turn may have left behind, would keep it from sleeping.
                Thread.interrupted();
            }
        }

        // Who ended the park has counted this worker as a searcher.
        if (this.parked.clear(worker)) {
            this.searchers.incrementAndGet();
        }
        if (keeper) {
            this.sleepsUntil = Long.MIN_VALUE;
            this.timekeeper.set(NOBODY);
        }
    }

    /** The timekeeper's sleep. Returns false if a timer is due. It may also wake for no reason. */
    private boolean sleepUntilTimer() {
        long until = this.pool.nextTimer();
        this.sleepsUntil = until;
        // One added before the announcement was made.
        if (this.pool.nextTimer() < until) {
            return true;
        }
        if (until == TimerWheel.NONE) {
            LockSupport.park(this);
            return true;
        }

        long wait = until - this.pool.now();
        if (wait <= 0) {
            return false;
        }
        LockSupport.parkNanos(this, wait);
        return true;
    }

    /** After the pool was closed. */
    void wakeAll() {
        for (TurnWorker worker : this.workers) {
            LockSupport.unpark(worker);
        }
    }
}
