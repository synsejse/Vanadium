package com.synsenetwork.vanadium.turn;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * One owner in a {@link TurnPool}: it has one turn at a time, and whoever has something for it signals it. Any thread.
 */
public final class TurnHandle {
    private enum State {
        IDLE,
        /** Its ready bit is set or about to be. */
        READY,
        RUNNING,
        /** Running, and something arrived that the turn may have missed. */
        RUNNING_SIGNALLED,
        /** Retired with its ready bit still out: whoever takes that frees the slot. */
        READY_RETIRED,
        /** Retired in its last turn, which frees the slot. */
        RUNNING_RETIRED,
        RETIRED
    }

    /** For {@link #waitingSince}: no turn is due, or it has begun. */
    static final long NOT_WAITING = -1;

    private final TurnPool pool;
    private final TurnShard shard;
    private final int home;
    final int slot;
    private final TurnPriority priority;
    private final Turn turn;

    private final AtomicReference<State> state = new AtomicReference<>(State.IDLE);

    /** In nanoseconds since the pool's start, or {@link TimerWheel#NONE}. */
    private final AtomicLong deadline = new AtomicLong(TimerWheel.NONE);

    /**
     * Since when it waits for a worker, in nanoseconds since the pool's start. Whoever makes it ready writes this
     * before the ready bit, and the worker that takes the bit clears it. So a time seen here is never that of a turn
     * that has begun.
     */
    private final AtomicLong readySince = new AtomicLong(NOT_WAITING);

    TurnHandle(TurnPool pool, TurnShard shard, int home, int slot, TurnPriority priority, Turn turn) {
        this.pool = pool;
        this.shard = shard;
        this.home = home;
        this.slot = slot;
        this.priority = priority;
        this.turn = turn;
    }

    /** The worker that runs it if that one has time. */
    public int home() {
        return this.home;
    }

    public TurnPriority priority() {
        return this.priority;
    }

    /** What it was admitted with, for reports. */
    public Turn turn() {
        return this.turn;
    }

    /**
     * Asks for a turn that begins after this call, and so sees what the caller wrote before it. Signals that come
     * before that turn begins share it. Returns false, and does nothing, if the owner has retired or the pool is
     * closed.
     */
    public boolean signal() {
        if (this.pool.isClosed()) {
            return false;
        }

        while (true) {
            State current = this.state.get();
            switch (current) {
                case IDLE -> {
                    if (this.state.compareAndSet(State.IDLE, State.READY)) {
                        this.readySince.setOpaque(this.pool.now());
                        this.shard.publish(this);
                        this.pool.parking.wake(this.home);
                        return true;
                    }
                }
                case RUNNING -> {
                    if (this.state.compareAndSet(State.RUNNING, State.RUNNING_SIGNALLED)) {
                        return true;
                    }
                }
                case READY, RUNNING_SIGNALLED -> {
                    // Coalescing still needs a release that the next turn acquires. A read alone cannot publish
                    // this caller's inbox writes. Retry if the turn began or ended meanwhile.
                    if (this.state.compareAndSet(current, current)) {
                        return true;
                    }
                }
                case READY_RETIRED, RUNNING_RETIRED, RETIRED -> {
                    return false;
                }
            }
        }
    }

    /**
     * {@linkplain #signal Signals} the owner at that time, or about a millisecond later. An owner has one timer, and
     * the earliest time asked for since it last went off counts. So a turn may come before it is due, and then asks
     * again.
     *
     * @param nanoTime in {@link System#nanoTime}; one that is over signals at once
     */
    public void schedule(long nanoTime) {
        long wanted = Math.max(0, nanoTime - this.pool.startNanos);
        long current;
        do {
            current = this.deadline.get();
            if (current <= wanted) {
                return;
            }
        } while (!this.deadline.compareAndSet(current, wanted));
        this.addTimer(wanted, this.pool.now());
    }

    /**
     * {@link #schedule} for the start of a slot. Does nothing while the clock is frozen, unless the slot is due: who
     * resumes it signals everyone.
     */
    public void scheduleSlot(TurnClock clock, long slot) {
        long now = System.nanoTime();
        long wait = clock.nanosUntil(slot, now);
        if (wait != TurnClock.NEVER) {
            this.schedule(now + wait);
        }
    }

    /**
     * Ends the owner: a turn that runs is its last, and one that hasn't begun doesn't. Its place in the pool is free
     * after that. Calling it again does nothing.
     */
    public void retire() {
        while (true) {
            State current = this.state.get();
            State next = switch (current) {
                case IDLE -> State.RETIRED;
                case READY -> State.READY_RETIRED;
                case RUNNING, RUNNING_SIGNALLED -> State.RUNNING_RETIRED;
                case READY_RETIRED, RUNNING_RETIRED, RETIRED -> current;
            };
            if (next == current) {
                return;
            }
            if (this.state.compareAndSet(current, next)) {
                if (next == State.RETIRED) {
                    this.shard.release(this.slot);
                }
                return;
            }
        }
    }

    /**
     * Since when the owner has waited for a worker, in nanoseconds since the pool's start, or {@link #NOT_WAITING}.
     * For reports, from any thread: one that has retired waits for nothing, whether or not its ready bit is out.
     */
    long waitingSince() {
        // Before the state: one that is ready after this was not retired when the time was read.
        long since = this.readySince.getAcquire();
        return this.state.get() == State.READY ? since : NOT_WAITING;
    }

    /** For the worker that took the ready bit, before {@link #begin}. Returns since when the owner waited. */
    long endWait() {
        long since = this.readySince.getOpaque();
        this.readySince.setOpaque(NOT_WAITING);
        return since;
    }

    /** For the worker that took the ready bit: whether there is a turn to run. If not, the owner has retired. */
    boolean begin() {
        if (!this.state.compareAndSet(State.READY, State.RUNNING)) {
            this.state.set(State.RETIRED);
            this.shard.release(this.slot);
            return false;
        }

        return true;
    }

    /**
     * After the turn. Returns whether the owner is ready again; its worker sees to it that someone is awake for it.
     * Signals during the turn could not have been served before, so the wait for the next one begins here.
     *
     * @param now when the turn ended, in nanoseconds since the pool's start
     */
    boolean end(long now) {
        if (this.state.compareAndSet(State.RUNNING, State.IDLE)) {
            return false;
        }
        if (this.state.compareAndSet(State.RUNNING_SIGNALLED, State.READY)) {
            this.readySince.setOpaque(now);
            this.shard.publish(this);
            return true;
        }

        this.state.set(State.RETIRED);
        this.shard.release(this.slot);
        return false;
    }

    /** For a sweep that took this owner's entry from the wheel: signals it, or puts a new entry there. */
    void checkDeadline() {
        while (true) {
            long current = this.deadline.get();
            if (current == TimerWheel.NONE) {
                return;
            }

            long now = this.pool.now();
            if (current > now) {
                this.addTimer(current, now);
                return;
            }
            if (this.deadline.compareAndSet(current, TimerWheel.NONE)) {
                this.signal();
                return;
            }
        }
    }

    private void addTimer(long deadline, long now) {
        this.pool.parking.timerAdded(this.shard.timers.add(this.slot, deadline, now));
    }
}
