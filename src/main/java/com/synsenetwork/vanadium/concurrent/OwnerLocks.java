package com.synsenetwork.vanadium.concurrent;

import org.jspecify.annotations.Nullable;

import java.util.Arrays;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Lock protocol for tasks that each own one object and occasionally write to another task's object, with no spatial
 * separation between them.
 *
 * <p>A task holds its own object's lock while it runs ({@link #beginOwn}, {@link #endOwn}). To write to a foreign
 * object it calls {@link #enterForeign}: it releases its own lock, then takes the target's, and {@link #exitForeign}
 * reverses that. Releasing first is what keeps the common cases free of deadlock: two tasks writing to each other each
 * hold only the other's lock, and a writer waits for a target's own task holding nothing. The cost is that the owner's
 * object is open to foreign writes while it is inside the scope, at a point where it was calling out anyway; a write
 * back to its own object inside the scope takes its lock like any other target.
 *
 * <p>Writes to state with no single owner pass a null target and serialize on one shared lock instead. Operations that
 * two owners start on each other symmetrically take both locks in an agreed order ({@link #enterPair}).
 *
 * <p>Nested scopes (a write whose side effects write a third object) hold one lock while waiting for another, so two of
 * them can wait on each other. A waiter therefore follows the chain of lock holders and what each waits for; if it
 * leads back to itself, it stops waiting and proceeds without that lock ({@link #cycles}). Locks outside this protocol
 * are invisible to that check, so every wait also has a limit ({@link #timeouts}). Either way one write runs
 * unprotected rather than stalling the tick.
 */
public final class OwnerLocks {
    private static final int SPINS = 2_000;

    /** Between two looks for a cycle, doubling from the first to the most. */
    private static final long FIRST_SLICE_NANOS = TimeUnit.MICROSECONDS.toNanos(200);
    private static final long MAX_SLICE_NANOS = TimeUnit.MILLISECONDS.toNanos(5);

    /** Holders that the look for a cycle follows at most. */
    private static final int MAX_CHAIN = 16;

    /** A lock that tells who holds it, which the look for a cycle follows. */
    public static final class Lock extends ReentrantLock {
        private @Nullable Thread holder() {
            return this.getOwner();
        }
    }

    /**
     * One thread's position in the protocol: plain state that only {@link OwnerLocks} changes. Each thread has its own.
     */
    static class Context {
        /** The lock of the task running on this thread, held or released for a foreign scope. */
        @Nullable Lock ownLock;

        /** Whether this thread holds {@link #ownLock}: false inside a foreign scope, or after a wait for it gave up. */
        private boolean ownHeld;

        /** Foreign scopes currently open on this thread. */
        int depth;

        /** The lock each open scope took, by depth; null where its wait gave up. */
        private @Nullable Lock[] held = new Lock[4];
    }

    private final long timeoutNanos;
    private final Lock shared = new Lock();

    /** What each parked thread waits for, read by others' look for a cycle. */
    private final ConcurrentHashMap<Thread, Lock> waiting = new ConcurrentHashMap<>();
    private final AtomicLong cycles = new AtomicLong();
    private final AtomicLong timeouts = new AtomicLong();

    OwnerLocks(long timeoutNanos) {
        this.timeoutNanos = timeoutNanos;
    }

    /** Waits abandoned because the waiter and a lock's holder were waiting for each other. */
    long cycles() {
        return this.cycles.get();
    }

    /** Waits abandoned after the time limit: a lock outside the protocol was probably involved. */
    long timeouts() {
        return this.timeouts.get();
    }

    /** Starts a task that owns {@code lock}'s object; waits for a foreign write to it to finish. */
    void beginOwn(Context context, Lock lock) {
        if (context.ownLock != null || context.depth != 0) {
            throw new IllegalStateException("an owner task is already running on this thread");
        }

        context.ownLock = lock;
        context.ownHeld = this.acquire(lock);
    }

    void endOwn(Context context) {
        if (context.depth != 0) {
            throw new IllegalStateException("owner task ended inside a foreign scope");
        }

        releaseOwn(context);
        context.ownLock = null;
    }

    /**
     * The running task's object has another owner's lock from now on: the task holds {@code lock} instead of the one it
     * had.
     */
    void changeOwn(Context context, Lock lock) {
        releaseOwn(context);
        context.ownLock = lock;
        if (context.depth == 0) {
            context.ownHeld = this.acquire(lock);
        }
    }

    /**
     * Opens a scope for writing to the object guarded by {@code target}, or to shared state with no single owner when
     * {@code target} is null. Scopes nest; each needs one {@link #exitForeign}.
     */
    void enterForeign(Context context, @Nullable Lock target) {
        this.open(context, target != null ? target : this.shared);
    }

    /**
     * Opens a scope that owns both the caller's object and another, for an operation the two owners can each start on
     * the other in the same instant (merging, pairing). Both sides must pass the two locks in the same order, so they
     * queue instead of each holding one lock and waiting for the other. Counts as two scopes: needs two
     * {@link #exitForeign} calls.
     */
    void enterPair(Context context, Lock first, Lock second) {
        this.open(context, first);
        this.open(context, second);
    }

    private void open(Context context, Lock lock) {
        if (context.depth == 0) {
            releaseOwn(context);
        }
        if (context.depth == context.held.length) {
            context.held = Arrays.copyOf(context.held, context.depth * 2);
        }
        context.held[context.depth++] = this.acquire(lock) ? lock : null;
    }

    /** Closes the innermost scope; closing the last takes the owner's lock back. */
    void exitForeign(Context context) {
        if (context.depth == 0) {
            throw new IllegalStateException("no foreign scope to exit");
        }

        int depth = --context.depth;
        Lock held = context.held[depth];
        if (held != null) {
            held.unlock();
            context.held[depth] = null;
        }
        if (depth == 0 && context.ownLock != null) {
            context.ownHeld = this.acquire(context.ownLock);
        }
    }

    /** Releases the owner's lock if this thread holds it: at a first foreign scope, and when the task ends. */
    private static void releaseOwn(Context context) {
        if (context.ownHeld) {
            context.ownHeld = false;
            context.ownLock.unlock();
        }
    }

    /** Whether the thread has {@code lock} now. Not if it gave up waiting. */
    private boolean acquire(Lock lock) {
        if (lock.tryLock()) {
            return true;
        }

        // Most waits are for the rest of one short task: spin through those without parking.
        for (int i = 0; i < SPINS; i++) {
            Thread.onSpinWait();
            if (!lock.isLocked() && lock.tryLock()) {
                return true;
            }
        }
        return this.await(lock);
    }

    private boolean await(Lock lock) {
        Thread current = Thread.currentThread();
        this.waiting.put(current, lock);

        boolean interrupted = false;
        try {
            long deadline = System.nanoTime() + this.timeoutNanos;
            long slice = FIRST_SLICE_NANOS;
            while (true) {
                try {
                    if (lock.tryLock(slice, TimeUnit.NANOSECONDS)) {
                        return true;
                    }
                } catch (InterruptedException _) {
                    interrupted = true;
                }

                if (this.leadsBackTo(current, lock)) {
                    this.cycles.incrementAndGet();
                    return false;
                }

                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    this.timeouts.incrementAndGet();
                    return false;
                }

                slice = Math.min(Math.min(slice * 2, MAX_SLICE_NANOS), remaining);
            }
        } finally {
            this.waiting.remove(current);
            if (interrupted) {
                current.interrupt();
            }
        }
    }

    /**
     * Whether {@code lock}'s holder waits, directly or through others that wait, for a lock that {@code thread} holds.
     */
    private boolean leadsBackTo(Thread thread, Lock lock) {
        Thread holder = lock.holder();
        for (int i = 0; i < MAX_CHAIN && holder != null; i++) {
            if (holder == thread) {
                return true;
            }

            Lock waited = this.waiting.get(holder);
            // A holder that is not waiting will release in its own time.
            if (waited == null) {
                return false;
            }

            holder = waited.holder();
        }
        return false;
    }
}
