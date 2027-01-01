package com.synsenetwork.vanadium.due;

import com.synsenetwork.vanadium.turn.Turn;
import com.synsenetwork.vanadium.turn.TurnHandle;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.ticks.ScheduledTick;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;

/**
 * The ticks that came to one column between two seals. It owns a single turn, which puts them in the order in which
 * they run. What it reads never changes, so the server thread may do the same work itself if the run is due before the
 * turn has got to it: nobody waits, the first result counts, and both are equal.
 *
 * <p>The turn only touches {@link #ticks} and {@link #ordered}. The rest is the server thread's.
 */
final class DueRun<T> implements Turn {
    private final DueColumn<T> column;
    private final long number;

    /** In the order of their arrival; nobody changes it any more. */
    private final List<ScheduledTick<T>> ticks;
    private final AtomicReference<@Nullable List<ScheduledTick<T>>> ordered = new AtomicReference<>();
    private final LongAdder orderedByTurns;

    /** {@link #ordered} once the run is due, or null before that. */
    private @Nullable List<ScheduledTick<T>> order;
    private boolean fromTurn;

    /** Of the next tick in {@link #order}. */
    private int next;

    /** The game time at which the next tick is due. */
    private long nextTime;

    /**
     * @param number   which no other run of the same {@link DueQueues} has
     * @param earliest the first game time at which one of the ticks is due
     */
    DueRun(DueColumn<T> column, long number, List<ScheduledTick<T>> ticks, long earliest, LongAdder orderedByTurns) {
        this.column = column;
        this.number = number;
        this.ticks = ticks;
        this.nextTime = earliest;
        this.orderedByTurns = orderedByTurns;
    }

    @Override
    public void run(TurnHandle handle, int worker) {
        if (this.ordered.get() == null && this.ordered.compareAndSet(null, this.inOrder())) {
            this.orderedByTurns.add(this.ticks.size());
        }
        handle.retire();
    }

    private List<ScheduledTick<T>> inOrder() {
        // Most runs are a single repeater or observer.
        if (this.ticks.size() == 1) {
            return this.ticks;
        }

        List<ScheduledTick<T>> sorted = new ArrayList<>(this.ticks);
        sorted.sort(ScheduledTick.DRAIN_ORDER);
        return sorted;
    }

    /**
     * Before the first {@link #head}. Takes the order that the turn has made, or makes it, and returns whether it had
     * to. Calling it again does nothing.
     */
    boolean prepare() {
        if (this.order != null) {
            return false;
        }

        List<ScheduledTick<T>> made = this.ordered.get();
        if (made == null) {
            List<ScheduledTick<T>> own = this.inOrder();
            made = this.ordered.compareAndExchange(null, own);
            if (made == null) {
                this.order = own;
                return true;
            }
        }
        this.order = made;
        this.fromTurn = true;
        return false;
    }

    DueColumn<T> column() {
        return this.column;
    }

    /** Decides between runs that are due at the same time. */
    long number() {
        return this.number;
    }

    /** How many ticks it began with. */
    int size() {
        return this.ticks.size();
    }

    long nextTime() {
        return this.nextTime;
    }

    /** Whether a turn has made the order that the run is used in. */
    boolean isFromTurn() {
        return this.fromTurn;
    }

    boolean isDue(long gameTime) {
        return !this.isExhausted() && this.nextTime <= gameTime;
    }

    boolean isExhausted() {
        return this.order != null && this.next == this.order.size();
    }

    ScheduledTick<T> head() {
        return Objects.requireNonNull(this.order, "the run was not prepared").get(this.next);
    }

    ScheduledTick<T> take() {
        ScheduledTick<T> tick = this.head();
        this.next++;
        if (!this.isExhausted()) {
            this.nextTime = this.head().triggerTick();
        }
        return tick;
    }

    /** Those not taken yet. */
    List<ScheduledTick<T>> remaining() {
        return this.order == null ? this.ticks : this.order.subList(this.next, this.order.size());
    }

    /** For the watchdog and crash reports. */
    @Override
    public String toString() {
        long key = this.column.key();
        return "the order of " + this.ticks.size() + " scheduled ticks in chunk " + ChunkPos.getX(key) + ", "
                + ChunkPos.getZ(key);
    }
}
