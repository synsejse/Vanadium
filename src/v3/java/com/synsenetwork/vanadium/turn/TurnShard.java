package com.synsenetwork.vanadium.turn;

import org.jspecify.annotations.Nullable;

import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.IntConsumer;

/**
 * The owners whose home is one worker: their slots, which of them are ready, and their timers. The worker looks here
 * first, and every other one may take from it just as well.
 */
final class TurnShard {
    private static final int PRIORITIES = TurnPriority.values().length;

    private final TurnPool pool;
    private final AtomicReferenceArray<@Nullable TurnHandle> handles;
    private final AtomicBits free;
    /** Where the search for a free slot goes on. */
    private volatile int freeCursor;

    /** By priority, the slots of owners that wait for a worker. */
    private final ReadySlots[] ready = new ReadySlots[PRIORITIES];
    /**
     * By priority, where the next search begins, so that owners take turns. Whoever takes one moves it, the home or
     * not: with a stalled home, a busy owner would otherwise keep the others from being found.
     */
    private final AtomicIntegerArray cursors = new AtomicIntegerArray(PRIORITIES);

    final TimerWheel timers;
    /** {@link #lookAt(int)}, made once because every look at the timers needs it. */
    private final IntConsumer lookAt = this::lookAt;

    /** @param slots a multiple of 64 */
    TurnShard(TurnPool pool, int slots) {
        this.pool = pool;
        this.handles = new AtomicReferenceArray<>(slots);
        this.timers = new TimerWheel(slots);
        this.free = new AtomicBits(slots);
        for (int slot = 0; slot < slots; slot++) {
            this.free.set(slot);
        }
        for (int priority = 0; priority < PRIORITIES; priority++) {
            this.ready[priority] = new ReadySlots(slots);
        }
    }

    /** Null if all slots are taken. */
    @Nullable TurnHandle admit(int home, TurnPriority priority, Turn turn) {
        int slot = this.free.take(this.freeCursor);
        if (slot < 0) {
            return null;
        }

        // In another word than the last one, so that signals of neighbours don't write to the same.
        this.freeCursor = (slot + Long.SIZE) % this.free.size();
        TurnHandle handle = new TurnHandle(this.pool, this, home, slot, priority, turn);
        this.handles.set(slot, handle);
        return handle;
    }

    /** Only for an owner that has no ready bit and gets none any more. */
    void release(int slot) {
        this.handles.set(slot, null);
        this.free.set(slot);
    }

    void publish(TurnHandle handle) {
        this.ready[handle.priority().ordinal()].set(handle.slot);
    }

    boolean hasReady(TurnPriority priority) {
        return !this.ready[priority.ordinal()].isEmpty();
    }

    /** How many owners of a priority wait for a worker, for reports. */
    int waiting(TurnPriority priority) {
        return this.ready[priority.ordinal()].bits.count();
    }

    /** How many slots are taken, for reports. */
    int owners() {
        return this.free.size() - this.free.count();
    }

    /** Takes a ready owner, which the caller then has to run; null if there is none. */
    @Nullable TurnHandle take(TurnPriority priority) {
        int index = priority.ordinal();
        ReadySlots slots = this.ready[index];
        int slot = slots.take(this.cursors.getOpaque(index));
        if (slot < 0) {
            return null;
        }

        this.cursors.setOpaque(index, (slot + 1) % slots.size());
        return this.handles.get(slot);
    }

    /** Signals the owners whose time has come. */
    void sweepTimers(long now) {
        this.timers.sweep(now, this.lookAt);
    }

    /** The slot may have another owner than the one the entry was for. */
    private void lookAt(int slot) {
        TurnHandle handle = this.handles.get(slot);
        if (handle != null) {
            handle.checkDeadline();
        }
    }

    void signalAll() {
        for (int slot = 0; slot < this.handles.length(); slot++) {
            TurnHandle handle = this.handles.get(slot);
            if (handle != null) {
                handle.signal();
            }
        }
    }
}
