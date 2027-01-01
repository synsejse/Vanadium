package com.synsenetwork.vanadium.turn;

import org.jspecify.annotations.Nullable;

/**
 * A thread of a {@link TurnPool}. It takes one owner at a time, so that a long turn holds up nobody else's: first from
 * its own {@link TurnShard}, and from the others when there is nothing. Who waits in the shard of a worker that is
 * stuck gets a share even if all others are busy, through regular visits.
 */
final class TurnWorker extends Thread {
    /** One turn in this many goes to another worker's shard first. */
    private static final int VISIT_INTERVAL = 8;

    private static final TurnPriority[] PRIORITIES = TurnPriority.values();

    private final TurnPool pool;
    private final int index;

    /** By priority, the time used times its cost. The lowest is next. This thread only. */
    private final long[] charged = new long[PRIORITIES.length];

    private int turnsToVisit = VISIT_INTERVAL;
    private int visited;

    /** Something became ready, or possible, without waking anyone: whoever takes another turn first has to. */
    private boolean owesWake;

    /** Written before {@link #running}, in {@link System#nanoTime}. */
    private volatile long runningSince;
    private volatile @Nullable TurnHandle running;

    TurnWorker(TurnPool pool, int index) {
        super("Vanadium-Turn-" + (index + 1));
        this.pool = pool;
        this.index = index;
        this.visited = index;
        this.setDaemon(true);
    }

    @Override
    public void run() {
        while (!this.pool.isClosed()) {
            TurnHandle handle = this.next();
            if (handle != null) {
                this.runTurn(handle);
            }
        }
    }

    boolean belongsTo(TurnPool pool) {
        return this.pool == pool;
    }

    /** For reports, from any thread; null if it runs nothing. */
    TurnPool.@Nullable RunningTurn runningTurn() {
        TurnHandle handle = this.running;
        if (handle == null) {
            return null;
        }
        return new TurnPool.RunningTurn(this.index, handle, System.nanoTime() - this.runningSince, this);
    }

    /** Waits for the next owner; null once the pool is closed. */
    private @Nullable TurnHandle next() {
        TurnHandle handle = this.takeWithoutSearch();
        if (handle != null) {
            if (this.owesWake) {
                this.owesWake = false;
                if (this.pool.hasReady()) {
                    this.pool.parking.wake(this.index);
                }
            }
            return handle;
        }

        this.pool.parking.beginSearch();
        // The end of a search looks for more work itself.
        this.owesWake = false;
        while (!this.pool.isClosed()) {
            for (int i = 0; i < this.pool.workerCount(); i++) {
                handle = this.takeFrom((this.index + i) % this.pool.workerCount());
                if (handle != null) {
                    this.pool.parking.endSearch(this.index);
                    return handle;
                }
            }
            this.pool.parking.park(this.index);
        }
        return null;
    }

    private @Nullable TurnHandle takeWithoutSearch() {
        if (--this.turnsToVisit == 0) {
            this.turnsToVisit = VISIT_INTERVAL;
            this.visited = (this.visited + 1) % this.pool.workerCount();
            TurnHandle handle = this.takeFrom(this.visited);
            if (handle != null) {
                return handle;
            }
        }
        return this.takeFrom(this.index);
    }

    /** Signals what is due in that worker's shard, and takes an owner of the priority that had least. */
    private @Nullable TurnHandle takeFrom(int home) {
        TurnShard shard = this.pool.shard(home);
        shard.sweepTimers(this.pool.now());

        int tried = 0;
        for (int i = 0; i < PRIORITIES.length; i++) {
            int least = -1;
            for (int j = 0; j < PRIORITIES.length; j++) {
                if ((tried & 1 << j) == 0 && (least < 0 || this.charged[j] < this.charged[least])) {
                    least = j;
                }
            }

            TurnHandle handle = this.take(shard, PRIORITIES[least]);
            if (handle != null) {
                // Those before it had nothing to do, which gives them no claim to time later.
                for (int j = 0; j < PRIORITIES.length; j++) {
                    if ((tried & 1 << j) != 0) {
                        this.charged[j] = this.charged[least];
                    }
                }
                return handle;
            }
            tried |= 1 << least;
        }
        return null;
    }

    private @Nullable TurnHandle take(TurnShard shard, TurnPriority priority) {
        if (priority != TurnPriority.BACKGROUND) {
            return shard.take(priority);
        }
        if (!shard.hasReady(priority) || !this.pool.beginBackground()) {
            return null;
        }

        TurnHandle handle = shard.take(priority);
        if (handle == null) {
            this.endBackground();
        }
        return handle;
    }

    /** Another worker may have passed by background work because of this one. */
    private void endBackground() {
        this.pool.endBackground();
        this.owesWake = true;
    }

    private void runTurn(TurnHandle handle) {
        if (handle.begin()) {
            long start = System.nanoTime();
            this.runningSince = start;
            this.running = handle;
            try {
                handle.turn().run(handle, this.index);
            } catch (Throwable t) {
                // What the owner keeps may be half changed, so it gets no other turn.
                handle.retire();
                this.pool.reportFailure(handle, t);
            }
            this.running = null;

            this.owesWake |= handle.end();
            int priority = handle.priority().ordinal();
            this.charged[priority] += Math.max(1, System.nanoTime() - start) * handle.priority().cost;
        }
        if (handle.priority() == TurnPriority.BACKGROUND) {
            this.endBackground();
        }
    }
}
