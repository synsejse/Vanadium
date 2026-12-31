package com.synsenetwork.vanadium.concurrent;

import com.synsenetwork.vanadium.tick.TickThread;
import org.jspecify.annotations.Nullable;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Arrays;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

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

    /**
     * A reentrant exclusive lock. Every entity has one, so it is one small object, without the second that a
     * {@code ReentrantLock} brings along. Uncontended, taking it costs a compare-and-set and a plain hold count, and
     * releasing it a volatile write and a look for waiters.
     */
    public static final class Lock {
        private static final VarHandle OWNER;
        private static final VarHandle WAITERS;

        static {
            try {
                MethodHandles.Lookup lookup = MethodHandles.lookup();
                OWNER = lookup.findVarHandle(Lock.class, "owner", Thread.class);
                WAITERS = lookup.findVarHandle(Lock.class, "waiters", Waiter.class);
            } catch (ReflectiveOperationException e) {
                throw new ExceptionInInitializerError(e);
            }
        }

        private volatile @Nullable Thread owner;

        /** How often the owner has taken it; only the owner touches it. */
        private int holds;

        /** The last to join a stack of waiting threads, those that gave up included. */
        private volatile @Nullable Waiter waiters;

        /** For tests. */
        public boolean isLocked() {
            return this.owner != null;
        }

        public boolean isHeldByCurrentThread() {
            return this.owner == Thread.currentThread();
        }

        /** Whether some thread is waiting for it; for tests. */
        public boolean hasQueuedThreads() {
            for (Waiter waiter = this.waiters; waiter != null; waiter = waiter.next) {
                if (waiter.active) {
                    return true;
                }
            }
            return false;
        }

        public boolean tryLock() {
            Thread current = Thread.currentThread();
            Thread held = this.owner;
            if (held == null) {
                if (!OWNER.compareAndSet(this, (Thread) null, current)) {
                    return false;
                }

                this.holds = 1;
                return true;
            }
            if (held == current) {
                this.holds++;
                return true;
            }
            return false;
        }

        public void unlock() {
            int remaining = this.holds - 1;
            if (remaining > 0) {
                this.holds = remaining;
                return;
            }
            if (remaining < 0 || this.owner != Thread.currentThread()) {
                throw new IllegalStateException("unlock by non-owner");
            }

            this.holds = 0;
            // Volatile, before the volatile read of the waiters: either this thread sees a waiter, or that one sees the
            // lock free when it looks again after it has joined.
            this.owner = null;
            if (this.waiters != null) {
                this.wakeAll();
            }
        }

        /** Joins the waiting threads. The caller must look for the lock again before it parks. */
        private Waiter pushWaiter(Thread thread) {
            Waiter waiter = new Waiter(thread);
            while (true) {
                Waiter head = this.waiters;
                waiter.next = head;
                if (WAITERS.compareAndSet(this, head, waiter)) {
                    return waiter;
                }
            }
        }

        private void deactivateWaiter(Waiter waiter) {
            waiter.active = false;
            // Only the top can go. None joins twice, so what is on top now was there all the time.
            if (this.waiters == waiter) {
                WAITERS.compareAndSet(this, waiter, waiter.next);
            }
        }

        private void wakeAll() {
            Waiter waiter = (Waiter) WAITERS.getAndSet(this, (Waiter) null);
            while (waiter != null) {
                waiter.unparked = true;
                if (waiter.active) {
                    LockSupport.unpark(waiter.thread);
                }
                waiter = waiter.next;
            }
        }
    }

    /** One wait of a thread for a {@link Lock}. */
    private static final class Waiter {
        private final Thread thread;
        private @Nullable Waiter next;
        private volatile boolean active = true;

        /** It has left the stack: whoever still waits has to join again. */
        private volatile boolean unparked;

        private Waiter(Thread thread) {
            this.thread = thread;
        }
    }

    /**
     * One thread's position in the protocol: plain state that only {@link OwnerLocks} changes. Each thread has its own.
     */
    public static class Context {
        /** The lock of the task running on this thread, held or released for a foreign scope. */
        @Nullable Lock ownLock;

        /** Whether this thread holds {@link #ownLock}: false inside a foreign scope, or after a wait for it gave up. */
        private boolean ownHeld;

        /** Foreign scopes currently open on this thread. */
        int depth;

        /** The lock each open scope took, by depth; null where its wait gave up. */
        private @Nullable Lock[] held = new Lock[4];

        /** The lock this thread is currently parked waiting for, read by other threads' look for a cycle. */
        private volatile @Nullable Lock waitingFor;
    }

    private final long timeoutNanos;
    private final Lock shared = new Lock();

    /** What waiting threads wait for whose context is not on a {@link TickThread}. */
    private final ConcurrentHashMap<Thread, Lock> waiting = new ConcurrentHashMap<>();
    private final AtomicLong cycles = new AtomicLong();
    private final AtomicLong timeouts = new AtomicLong();

    public OwnerLocks(long timeoutNanos) {
        this.timeoutNanos = timeoutNanos;
    }

    /** Waits abandoned because the waiter and a lock's holder were waiting for each other. */
    public long cycles() {
        return this.cycles.get();
    }

    /** Waits abandoned after the time limit: a lock outside the protocol was probably involved. */
    public long timeouts() {
        return this.timeouts.get();
    }

    /** Starts a task that owns {@code lock}'s object; waits for a foreign write to it to finish. */
    public void beginOwn(Context context, Lock lock) {
        if (context.ownLock != null || context.depth != 0) {
            throw new IllegalStateException("an owner task is already running on this thread");
        }

        context.ownLock = lock;
        context.ownHeld = this.acquire(context, lock);
    }

    public void endOwn(Context context) {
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
    public void changeOwn(Context context, Lock lock) {
        releaseOwn(context);
        context.ownLock = lock;
        if (context.depth == 0) {
            context.ownHeld = this.acquire(context, lock);
        }
    }

    /**
     * Opens a scope for writing to the object guarded by {@code target}, or to shared state with no single owner when
     * {@code target} is null. Scopes nest; each needs one {@link #exitForeign}.
     */
    public void enterForeign(Context context, @Nullable Lock target) {
        this.open(context, target != null ? target : this.shared);
    }

    /**
     * Opens a scope that owns both the caller's object and another, for an operation the two owners can each start on
     * the other in the same instant (merging, pairing). Both sides must pass the two locks in the same order, so they
     * queue instead of each holding one lock and waiting for the other. Counts as two scopes: needs two
     * {@link #exitForeign} calls.
     */
    public void enterPair(Context context, Lock first, Lock second) {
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
        context.held[context.depth++] = this.acquire(context, lock) ? lock : null;
    }

    /** Closes the innermost scope; closing the last takes the owner's lock back. */
    public void exitForeign(Context context) {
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
            context.ownHeld = this.acquire(context, context.ownLock);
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
    private boolean acquire(Context context, Lock lock) {
        if (lock.tryLock()) {
            return true;
        }

        // Most waits are for the rest of one short task: spin through those without parking.
        for (int i = 0; i < SPINS; i++) {
            Thread.onSpinWait();
            if (lock.owner == null && lock.tryLock()) {
                return true;
            }
        }
        return this.await(context, lock);
    }

    private boolean await(Context context, Lock lock) {
        Thread current = Thread.currentThread();
        boolean onWorker = current instanceof TickThread worker && worker.context == context;
        context.waitingFor = lock;
        if (!onWorker) {
            this.waiting.put(current, lock);
        }

        Waiter waiter = null;
        boolean interrupted = false;
        try {
            long deadline = System.nanoTime() + this.timeoutNanos;
            long slice = FIRST_SLICE_NANOS;
            while (true) {
                long sliceEnd = System.nanoTime() + slice;
                while (true) {
                    if (lock.tryLock()) {
                        return true;
                    }

                    long sliceRemaining = sliceEnd - System.nanoTime();
                    if (sliceRemaining <= 0) {
                        break;
                    }

                    if (waiter == null || waiter.unparked) {
                        waiter = lock.pushWaiter(current);
                        if (lock.tryLock()) {
                            return true;
                        }
                    }
                    LockSupport.parkNanos(lock, sliceRemaining);
                    interrupted |= Thread.interrupted();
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
            if (waiter != null) {
                lock.deactivateWaiter(waiter);
            }
            context.waitingFor = null;
            if (!onWorker) {
                this.waiting.remove(current);
            }
            if (interrupted) {
                current.interrupt();
            }
        }
    }

    /**
     * Whether {@code lock}'s holder waits, directly or through others that wait, for a lock that {@code thread} holds.
     */
    private boolean leadsBackTo(Thread thread, Lock lock) {
        Thread holder = lock.owner;
        for (int i = 0; i < MAX_CHAIN && holder != null; i++) {
            if (holder == thread) {
                return true;
            }

            Lock waited = this.waitedForBy(holder);
            // A holder that is not waiting will release in its own time.
            if (waited == null) {
                return false;
            }

            holder = waited.owner;
        }
        return false;
    }

    private @Nullable Lock waitedForBy(Thread thread) {
        if (thread instanceof TickThread worker && worker.context instanceof Context context) {
            Lock waited = context.waitingFor;
            if (waited != null) {
                return waited;
            }
        }
        return this.waiting.get(thread);
    }
}
