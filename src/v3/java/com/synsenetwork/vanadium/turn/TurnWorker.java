package com.synsenetwork.vanadium.turn;

import org.jspecify.annotations.Nullable;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;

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
    /** Null if the workers have no places. */
    private final @Nullable WorkerLocality locality;

    /** By priority, the time used times its cost. The lowest is next. This thread only. */
    private final long[] charged = new long[PRIORITIES.length];

    /**
     * By priority, the turns that have ended, and how long all of them took. For reports, which may read them a moment
     * apart. Only this thread writes, so it needs no atomic addition.
     */
    private final AtomicLongArray endedTurns = new AtomicLongArray(PRIORITIES.length);
    private final AtomicLong endedNanos = new AtomicLong();

    /** By priority, the turns that began here although their owner has another home. Written like the above. */
    private final AtomicLongArray awayTurns = new AtomicLongArray(PRIORITIES.length);
    /** How long owners waited for the turns that began here: {@link DelayBuckets} for each priority in turn. */
    private final AtomicLongArray delays = new AtomicLongArray(PRIORITIES.length * DelayBuckets.COUNT);

    private int turnsToVisit = VISIT_INTERVAL;
    private int visited;

    /** Something became ready, or possible, without waking anyone: whoever takes another turn first has to. */
    private boolean owesWake;

    /** Written before {@link #running}, in {@link System#nanoTime}. */
    private volatile long runningSince;
    private volatile @Nullable TurnHandle running;

    TurnWorker(TurnPool pool, int index, @Nullable WorkerLocality locality) {
        super("Vanadium-Turn-" + (index + 1));
        this.pool = pool;
        this.index = index;
        this.locality = locality;
        this.visited = index;
        this.setDaemon(true);
    }

    @Override
    public void run() {
        if (!this.pool.enterPlace(this.index)) {
            return;
        }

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

    /** How many turns of a priority have ended. Any thread. */
    long endedTurns(TurnPriority priority) {
        return this.endedTurns.getOpaque(priority.ordinal());
    }

    /** How many turns of a priority began here although their owner has another home. Any thread. */
    long awayTurns(TurnPriority priority) {
        return this.awayTurns.getOpaque(priority.ordinal());
    }

    /** How many turns of a priority began here although their owner's home is on another NUMA node. Any thread. */
    long remoteTurns(TurnPriority priority) {
        return this.locality == null ? 0 : this.locality.remoteTurns(priority);
    }

    /** Adds how many turns of a priority began here after which delay, by {@link DelayBuckets}. Any thread. */
    void addDelays(TurnPriority priority, long[] totals) {
        int first = priority.ordinal() * DelayBuckets.COUNT;
        for (int i = 0; i < DelayBuckets.COUNT; i++) {
            totals[i] += this.delays.getOpaque(first + i);
        }
    }

    /** How long this worker has been in turns, with the one that runs. One that ends meanwhile may be missing. */
    long busyNanos() {
        long ended = this.endedNanos.getOpaque();
        TurnPool.RunningTurn turn = this.runningTurn();
        return turn == null ? ended : ended + Math.max(0, turn.nanos());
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
                handle = this.takeFrom(this.searched(i));
                if (handle != null) {
                    this.pool.parking.endSearch(this.index);
                    return handle;
                }
            }
            this.pool.parking.park(this.index);
        }
        return null;
    }

    /** Whose shard to search or whose worker to wake after trying this many others. Any thread. */
    int searched(int step) {
        return this.locality == null ? (this.index + step) % this.pool.workerCount() : this.locality.searched(step);
    }

    private @Nullable TurnHandle takeWithoutSearch() {
        if (--this.turnsToVisit == 0) {
            this.turnsToVisit = VISIT_INTERVAL;
            // Every worker in turn, however far: a search that finds enough on its own node never gets to the others.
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
        long start = System.nanoTime();
        long waited = start - this.pool.startNanos - handle.endWait();
        if (handle.begin()) {
            this.countBegun(handle, waited);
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

            long end = System.nanoTime();
            this.owesWake |= handle.end(end - this.pool.startNanos);
            int priority = handle.priority().ordinal();
            long nanos = Math.max(1, end - start);
            this.charged[priority] += nanos * handle.priority().cost;
            this.endedTurns.setOpaque(priority, this.endedTurns.getPlain(priority) + 1);
            this.endedNanos.setOpaque(this.endedNanos.getPlain() + nanos);
        }
        if (handle.priority() == TurnPriority.BACKGROUND) {
            this.endBackground();
        }
    }

    /** Before the turn, so that one that is stuck counts as well. */
    private void countBegun(TurnHandle handle, long waited) {
        int priority = handle.priority().ordinal();
        int delay = priority * DelayBuckets.COUNT + DelayBuckets.of(Math.max(0, waited));
        this.delays.setOpaque(delay, this.delays.getPlain(delay) + 1);
        if (handle.home() != this.index) {
            this.awayTurns.setOpaque(priority, this.awayTurns.getPlain(priority) + 1);
            if (this.locality != null) {
                this.locality.countAway(handle);
            }
        }
    }
}
