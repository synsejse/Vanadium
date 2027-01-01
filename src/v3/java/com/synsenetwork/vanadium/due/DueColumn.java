package com.synsenetwork.vanadium.due;

import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.ticks.SavedTick;
import net.minecraft.world.ticks.ScheduledTick;
import org.jspecify.annotations.Nullable;

import java.util.AbstractQueue;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

/**
 * The scheduled ticks of one kind in one column, in place of the queue in vanilla's {@code LevelChunkTicks}. Ticks that
 * arrive are only collected. {@link DueQueues} seals them into a {@link DueRun}, and takes them out of it when they are
 * due. Until then they all are here, for saves, copies and counts, whatever the turns are doing.
 *
 * <p>Vanilla's container keeps out duplicates before they get here. {@link #peek}, {@link #poll} and {@link #removeIf}
 * look at every tick: nothing that runs in each game tick uses them. The iterator goes over a copy and can't remove.
 * Server thread.
 */
public final class DueColumn<T> extends AbstractQueue<ScheduledTick<T>> {
    private final DueQueues<T> queues;

    /** Packed chunk position. */
    private final long key;

    /** Vanilla's, which tells whether a block or fluid has a tick in the queue. A tick that is admitted leaves it. */
    private final Set<ScheduledTick<?>> positions;

    private List<ScheduledTick<T>> arrivals = new ArrayList<>();
    /** When the first of {@link #arrivals} is due. */
    private long earliest = Long.MAX_VALUE;

    /** Those that have ticks left. */
    private final List<DueRun<T>> runs = new ArrayList<>();
    private int size;

    DueColumn(DueQueues<T> queues, long key, Set<ScheduledTick<?>> positions) {
        this.queues = queues;
        this.key = key;
        this.positions = positions;
    }

    long key() {
        return this.key;
    }

    @Override
    public boolean offer(ScheduledTick<T> tick) {
        if (this.arrivals.isEmpty()) {
            this.queues.noteArrivals(this);
        }
        this.arrivals.add(tick);
        this.earliest = Math.min(this.earliest, tick.triggerTick());
        this.size++;
        return true;
    }

    /**
     * Makes a run of what has arrived since the last call. Only for a column that has arrivals.
     *
     * @param number the run's, which no other has
     */
    DueRun<T> seal(long number) {
        DueRun<T> run = new DueRun<>(this, number, this.arrivals, this.earliest, this.queues.orderedByTurns());
        this.runs.add(run);
        this.resetArrivals();
        return run;
    }

    private void resetArrivals() {
        this.arrivals = new ArrayList<>();
        this.earliest = Long.MAX_VALUE;
    }

    /** Takes the next tick out of one of its runs. From then on the same block can be scheduled again. */
    ScheduledTick<T> admit(DueRun<T> run) {
        ScheduledTick<T> tick = run.take();
        this.positions.remove(tick);
        this.size--;
        if (run.isExhausted()) {
            this.runs.remove(run);
        }
        return tick;
    }

    /**
     * Puts its ticks that were admitted and have not run in front of those that vanilla has packed. They are due
     * first, and a chunk that is loaded again runs them in this order.
     *
     * @param gameTime what the saved delays count from
     */
    public void packAdmitted(List<SavedTick<T>> packed, long gameTime) {
        int index = 0;
        for (ScheduledTick<T> tick : this.queues.admitted()) {
            if (ChunkPos.pack(tick.pos()) == this.key) {
                packed.add(index++, tick.toSavedTick(gameTime));
            }
        }
    }

    /** Takes ticks out as if they had never been scheduled. */
    public void removeScheduled(Predicate<ScheduledTick<T>> test) {
        this.removeIf(tick -> {
            boolean removed = test.test(tick);
            if (removed) {
                this.positions.remove(tick);
            }
            return removed;
        });
    }

    @Override
    public int size() {
        return this.size;
    }

    @Override
    public Iterator<ScheduledTick<T>> iterator() {
        return Collections.unmodifiableList(this.copy()).iterator();
    }

    private List<ScheduledTick<T>> copy() {
        List<ScheduledTick<T>> ticks = new ArrayList<>(this.size);
        for (DueRun<T> run : this.runs) {
            ticks.addAll(run.remaining());
        }
        ticks.addAll(this.arrivals);
        return ticks;
    }

    @Override
    public @Nullable ScheduledTick<T> peek() {
        return this.size == 0 ? null : Collections.min(this.copy(), ScheduledTick.DRAIN_ORDER);
    }

    @Override
    public @Nullable ScheduledTick<T> poll() {
        ScheduledTick<T> first = this.peek();
        if (first != null) {
            this.removeIf(tick -> tick == first);
        }
        return first;
    }

    /** Begins again with the ticks that stay, because a worker may be reading the runs. */
    @Override
    public boolean removeIf(Predicate<? super ScheduledTick<T>> filter) {
        List<ScheduledTick<T>> kept = this.copy();
        if (!kept.removeIf(filter)) {
            return false;
        }

        this.clear();
        this.addAll(kept);
        return true;
    }

    /**
     * {@link DueQueues} refers neither to the column nor to its ticks afterwards, whenever they would have been due.
     * Only a turn that was signalled already keeps its run until a worker has got to it.
     */
    @Override
    public void clear() {
        for (DueRun<T> run : this.runs) {
            this.queues.forget(run);
        }
        this.runs.clear();
        if (!this.arrivals.isEmpty()) {
            this.queues.forgetArrivals(this);
            this.resetArrivals();
        }
        this.size = 0;
    }
}
