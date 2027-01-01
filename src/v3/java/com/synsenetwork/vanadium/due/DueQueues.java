package com.synsenetwork.vanadium.due;

import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import it.unimi.dsi.fastutil.HashCommon;
import it.unimi.dsi.fastutil.objects.ReferenceLinkedOpenHashSet;
import net.minecraft.world.ticks.ScheduledTick;

import java.util.Comparator;
import java.util.Iterator;
import java.util.PriorityQueue;
import java.util.Queue;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.LongPredicate;

/**
 * Finds the scheduled ticks of one kind that are due, among the {@link DueColumn}s of one level. What arrives in a
 * column is sealed into a {@link DueRun} once per tick, which a turn puts in order while the server thread goes on.
 * The server thread only looks at the runs that are due, not at every column, and merges them.
 *
 * <p>Time is the level's game time, so ticks stand still while the game is frozen, and follow {@code /tick step} and
 * {@code /tick sprint}. The turns have no clock: to put ticks in order changes nothing in the world, and they also do
 * it while the game is frozen.
 *
 * <p>Knows nothing of vanilla's containers, so that it can be tested without Minecraft's mixins; {@link DueTicks}
 * connects the two. Server thread, except {@link #progress}.
 */
final class DueQueues<T> {
    /** So few ticks stay with the server thread: a worker costs more to wake. Chosen, not measured. */
    static final int MAX_UNAIDED = 8;

    /** No two runs are equal in it, or {@link #waiting} would keep only one of them. */
    private static final Comparator<DueRun<?>> TIME_ORDER = Comparator.<DueRun<?>>comparingLong(DueRun::nextTime)
            .thenComparingLong(DueRun::number);

    /**
     * For runs that are prepared. What has been due for longest comes first, also between columns, where vanilla goes
     * by priority alone. That only differs for ticks that had to wait.
     */
    private static final Comparator<DueRun<?>> HEAD_ORDER =
            (first, second) -> ScheduledTick.DRAIN_ORDER.compare(first.head(), second.head());

    private final TurnPool turns;
    private final LongPredicate isTicking;

    /** Where ticks go that are due. Whoever runs them takes them out. */
    private final Queue<ScheduledTick<T>> admitted;

    /** Columns to {@link #seal}: those that have arrivals. */
    private final ReferenceLinkedOpenHashSet<DueColumn<T>> arrivals = new ReferenceLinkedOpenHashSet<>();

    /**
     * All runs that have ticks left. A tree, because a column that goes takes its runs out: they may be due in years,
     * and the game may be frozen. {@link DueRun#nextTime} only changes while the run is not in here.
     */
    private final TreeSet<DueRun<T>> waiting = new TreeSet<>(TIME_ORDER);

    /** The {@link DueRun#number} of the next run. */
    private long nextNumber;

    /** Only used within {@link #collect}. */
    private final PriorityQueue<DueRun<T>> due = new PriorityQueue<>(HEAD_ORDER);

    private final LongAdder orderedByTurns = new LongAdder();
    private final LongAdder orderedLate = new LongAdder();
    private final LongAdder admittedCount = new LongAdder();
    private final LongAdder admittedFromTurns = new LongAdder();

    /**
     * @param isTicking whether scheduled ticks may run in a column, by packed chunk position
     * @param admitted  gets the ticks that are due, in the order in which they have to run
     */
    DueQueues(TurnPool turns, LongPredicate isTicking, Queue<ScheduledTick<T>> admitted) {
        this.turns = turns;
        this.isTicking = isTicking;
        this.admitted = admitted;
    }

    /**
     * A new column without ticks. {@link DueColumn#clear} ends it.
     *
     * @param key       packed chunk position
     * @param positions has the ticks in the column's queue, by position and type
     */
    DueColumn<T> column(long key, Set<ScheduledTick<?>> positions) {
        return new DueColumn<>(this, key, positions);
    }

    Queue<ScheduledTick<T>> admitted() {
        return this.admitted;
    }

    LongAdder orderedByTurns() {
        return this.orderedByTurns;
    }

    /** For a column that had no arrivals before. */
    void noteArrivals(DueColumn<T> column) {
        this.arrivals.add(column);
    }

    /** For a column whose arrivals are gone before they were sealed. */
    void forgetArrivals(DueColumn<T> column) {
        this.arrivals.remove(column);
    }

    /** For a run whose column has no use for it any more. A turn that has it still ends, and changes nothing. */
    void forget(DueRun<T> run) {
        this.waiting.remove(run);
    }

    /** Hands what has arrived to the turns. */
    void seal() {
        for (DueColumn<T> column : this.arrivals) {
            DueRun<T> run = column.seal(this.nextNumber++);
            this.waiting.add(run);
            if (run.size() > MAX_UNAIDED) {
                this.handOver(run);
            }
        }
        this.arrivals.clear();
    }

    /** Without room in the pool the run stays as it is, and is put in order when it is due. */
    private void handOver(DueRun<T> run) {
        int home = Math.floorMod(HashCommon.mix(run.column().key()), this.turns.workerCount());
        TurnHandle handle = this.turns.admit(TurnPriority.ORDINARY, home, run);
        if (handle != null) {
            handle.signal();
        }
    }

    /**
     * Admits the ticks that are due, in order. What is over the limit stays in its queue, and comes first next time.
     *
     * @param limit how many ticks may be admitted and not have run
     */
    void collect(long gameTime, int limit) {
        this.seal();
        this.findDue(gameTime);

        int before = this.admitted.size();
        while (this.admitted.size() < limit && !this.due.isEmpty()) {
            this.drain(this.due.poll(), gameTime, limit);
        }
        this.admittedCount.add(this.admitted.size() - before);

        this.waiting.addAll(this.due);
        this.due.clear();
    }

    /** Runs in columns that don't tick stay, and are asked for in each tick: nobody tells when one begins to. */
    private void findDue(long gameTime) {
        Iterator<DueRun<T>> runs = this.waiting.iterator();
        while (runs.hasNext()) {
            DueRun<T> run = runs.next();
            if (run.nextTime() > gameTime) {
                return;
            }
            if (!this.isTicking.test(run.column().key())) {
                continue;
            }

            runs.remove();
            if (run.prepare() && run.size() > MAX_UNAIDED) {
                this.orderedLate.add(run.size());
            }
            this.due.add(run);
        }
    }

    /** Admits ticks of this run until another one has the next, and puts it back. */
    private void drain(DueRun<T> run, long gameTime, int limit) {
        DueRun<T> other = this.due.peek();
        int before = this.admitted.size();
        do {
            this.admitted.add(run.column().admit(run));
        } while (this.admitted.size() < limit && run.isDue(gameTime)
                && (other == null || HEAD_ORDER.compare(run, other) <= 0));
        if (run.isFromTurn()) {
            this.admittedFromTurns.add(this.admitted.size() - before);
        }

        if (run.isDue(gameTime)) {
            this.due.add(run);
        } else if (!run.isExhausted()) {
            this.waiting.add(run);
        }
    }

    /** How many runs and columns with arrivals it refers to. Only for tests. */
    int heldCount() {
        return this.waiting.size() + this.arrivals.size();
    }

    /** Any thread. */
    DueProgress progress() {
        return new DueProgress(this.orderedByTurns.sum(), this.orderedLate.sum(), this.admittedCount.sum(),
                this.admittedFromTurns.sum());
    }
}
