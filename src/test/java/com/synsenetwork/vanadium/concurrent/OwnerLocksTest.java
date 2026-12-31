package com.synsenetwork.vanadium.concurrent;

import com.synsenetwork.vanadium.live.Threads;
import com.synsenetwork.vanadium.tick.TickThread;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static com.synsenetwork.vanadium.live.Threads.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class OwnerLocksTest {
    /** Longer than any test here may take, so that none passes by a wait that gave up. */
    private static final long TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(30);

    /** What one task owns and another writes to. */
    private static final class Owned {
        private final OwnerLocks.Lock lock = new OwnerLocks.Lock();

        /** True only while its owner holds its lock outside a foreign scope. */
        private final AtomicBoolean owning = new AtomicBoolean();
    }

    @Test
    void ownersWritingToEachOtherNeverOverlapTheOwnerAndNeverDeadlock() {
        OwnerLocks locks = new OwnerLocks(TIMEOUT_NANOS);
        Owned a = new Owned();
        Owned b = new Owned();
        AtomicInteger violations = new AtomicInteger();
        CyclicBarrier bothRunning = new CyclicBarrier(2);

        Threads.runTogether(2, Duration.ofSeconds(20), thread -> {
            Owned own = thread == 0 ? a : b;
            Owned other = thread == 0 ? b : a;
            OwnerLocks.Context context = new OwnerLocks.Context();
            locks.beginOwn(context, own.lock);
            own.owning.set(true);
            try {
                // Both owners are inside their tasks before either writes to the other.
                await(bothRunning);
                for (int i = 0; i < 2_000; i++) {
                    own.owning.set(false);
                    locks.enterForeign(context, other.lock);
                    try {
                        if (other.owning.get() || !other.lock.isHeldByCurrentThread()
                                || own.lock.isHeldByCurrentThread()) {
                            violations.incrementAndGet();
                        }
                    } finally {
                        locks.exitForeign(context);
                    }

                    if (!own.lock.isHeldByCurrentThread()) {
                        violations.incrementAndGet();
                    }
                    own.owning.set(true);
                }
                own.owning.set(false);
            } finally {
                locks.endOwn(context);
            }
        });

        assertEquals(0, violations.get(), "a foreign write overlapped its target's owner");
        assertEquals(0, locks.timeouts() + locks.cycles());
        assertFalse(a.lock.isLocked() || b.lock.isLocked());
    }

    @Test
    void aTaskHoldsWhateverLockItsObjectHasNow() {
        OwnerLocks locks = new OwnerLocks(TIMEOUT_NANOS);
        OwnerLocks.Lock first = new OwnerLocks.Lock();
        OwnerLocks.Lock second = new OwnerLocks.Lock();
        OwnerLocks.Context context = new OwnerLocks.Context();
        locks.beginOwn(context, first);
        locks.changeOwn(context, second);
        assertTrue(second.isHeldByCurrentThread() && !first.isLocked());

        // Inside a scope the task's object is open to others, and stays so.
        locks.enterForeign(context, new OwnerLocks.Lock());
        locks.changeOwn(context, first);
        assertFalse(first.isLocked() || second.isLocked());
        locks.exitForeign(context);
        assertTrue(first.isHeldByCurrentThread() && !second.isLocked());

        locks.endOwn(context);
        assertFalse(first.isLocked());
    }

    @Test
    void foreignWriteWaitsForTheOwnersTask() throws Exception {
        OwnerLocks locks = new OwnerLocks(TIMEOUT_NANOS);
        OwnerLocks.Lock target = new OwnerLocks.Lock();
        CountDownLatch ownerRunning = new CountDownLatch(1);
        CountDownLatch releaseOwner = new CountDownLatch(1);
        CountDownLatch writerEntering = new CountDownLatch(1);
        List<String> order = Collections.synchronizedList(new ArrayList<>());

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> owner = pool.submit(() -> {
                OwnerLocks.Context context = new OwnerLocks.Context();
                locks.beginOwn(context, target);
                ownerRunning.countDown();
                await(releaseOwner);
                order.add("owner done");
                locks.endOwn(context);
            });
            await(ownerRunning);

            Future<?> writer = pool.submit(() -> {
                OwnerLocks.Context context = new OwnerLocks.Context();
                locks.beginOwn(context, new OwnerLocks.Lock());
                writerEntering.countDown();
                locks.enterForeign(context, target);
                order.add("write");
                locks.exitForeign(context);
                locks.endOwn(context);
            });
            await(writerEntering);

            // The writer can only be queued behind the owner: wait until it is, then let the owner finish.
            spinUntil(target::hasQueuedThreads, "writer never waited for the owner");
            assertFalse(writer.isDone());
            releaseOwner.countDown();
            owner.get(10, TimeUnit.SECONDS);
            writer.get(10, TimeUnit.SECONDS);
        } finally {
            releaseOwner.countDown();
            pool.shutdownNow();
        }

        assertEquals(List.of("owner done", "write"), order);
        assertEquals(0, locks.timeouts() + locks.cycles());
    }

    private static void spinUntil(BooleanSupplier condition, String failure) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, failure);
            Thread.onSpinWait();
        }
    }

    @Test
    void scopesNestAndRestoreInOrder() {
        OwnerLocks locks = new OwnerLocks(TIMEOUT_NANOS);
        OwnerLocks.Lock own = new OwnerLocks.Lock();
        OwnerLocks.Lock first = new OwnerLocks.Lock();
        OwnerLocks.Lock second = new OwnerLocks.Lock();
        OwnerLocks.Context context = new OwnerLocks.Context();
        locks.beginOwn(context, own);
        assertSame(own, context.ownLock);
        assertTrue(own.isHeldByCurrentThread());
        locks.enterForeign(context, first);
        assertFalse(own.isHeldByCurrentThread(), "the owner stayed closed inside a foreign scope");
        locks.enterForeign(context, second);
        // Reentrant target.
        locks.enterForeign(context, first);
        // Shared state.
        locks.enterForeign(context, null);
        // A write back to the owner's object takes its lock again.
        locks.enterForeign(context, own);
        assertEquals(5, context.depth);
        assertTrue(first.isHeldByCurrentThread() && second.isHeldByCurrentThread() && own.isHeldByCurrentThread());

        locks.exitForeign(context);
        assertFalse(own.isHeldByCurrentThread());
        for (int i = 0; i < 3; i++) {
            locks.exitForeign(context);
        }
        assertTrue(first.isHeldByCurrentThread() && !second.isLocked() && !own.isLocked());
        locks.exitForeign(context);
        assertTrue(own.isHeldByCurrentThread() && !first.isLocked());
        locks.endOwn(context);
        assertFalse(own.isLocked());

        // Outside an owner task a scope still excludes the target's owner.
        locks.enterForeign(context, first);
        assertTrue(first.isHeldByCurrentThread());
        locks.exitForeign(context);
        assertFalse(first.isLocked());
    }

    @Test
    void pairScopesOnEachOtherQueueWithoutACycle() {
        OwnerLocks locks = new OwnerLocks(TIMEOUT_NANOS);
        OwnerLocks.Lock a = new OwnerLocks.Lock();
        OwnerLocks.Lock b = new OwnerLocks.Lock();
        AtomicInteger inside = new AtomicInteger();
        AtomicInteger overlapped = new AtomicInteger();
        CyclicBarrier bothRunning = new CyclicBarrier(2);

        Threads.runTogether(2, Duration.ofSeconds(20), thread -> {
            OwnerLocks.Lock own = thread == 0 ? a : b;
            OwnerLocks.Lock other = thread == 0 ? b : a;
            OwnerLocks.Context context = new OwnerLocks.Context();
            locks.beginOwn(context, own);
            await(bothRunning);
            for (int i = 0; i < 2_000; i++) {
                // The same order on both sides.
                locks.enterPair(context, a, b);
                if (inside.incrementAndGet() != 1 || !own.isHeldByCurrentThread() || !other.isHeldByCurrentThread()) {
                    overlapped.incrementAndGet();
                }
                inside.decrementAndGet();
                locks.exitForeign(context);
                locks.exitForeign(context);
                assertTrue(own.isHeldByCurrentThread() && !other.isHeldByCurrentThread());
            }
            locks.endOwn(context);
        });

        assertEquals(0, overlapped.get(), "two pair scopes on the same pair overlapped");
        assertEquals(0, locks.cycles() + locks.timeouts());
        assertFalse(a.isLocked() || b.isLocked());
    }

    @Test
    void nestedWritersWaitingForEachOtherAreReleasedByTheCycleCheck() {
        OwnerLocks locks = new OwnerLocks(TIMEOUT_NANOS);
        OwnerLocks.Lock x = new OwnerLocks.Lock();
        OwnerLocks.Lock y = new OwnerLocks.Lock();
        CyclicBarrier bothHolding = new CyclicBarrier(2);
        Threads.runTogether(2, Duration.ofSeconds(15), thread -> {
            OwnerLocks.Context context = new OwnerLocks.Context();
            if (thread == 0) {
                writeNested(locks, context, x, y, bothHolding);
            } else {
                writeNested(locks, context, y, x, bothHolding);
            }
        });
        assertReleasedByTheCycleCheck(locks, x, y);
    }

    /** A task that writes to one object from within a write to another, as a second one does the other way round. */
    private static void writeNested(OwnerLocks locks, OwnerLocks.Context context, OwnerLocks.Lock first,
                                    OwnerLocks.Lock second, CyclicBarrier bothHolding) {
        locks.beginOwn(context, new OwnerLocks.Lock());
        locks.enterForeign(context, first);
        await(bothHolding);
        // Each holds one and wants the other.
        locks.enterForeign(context, second);
        locks.exitForeign(context);
        locks.exitForeign(context);
        locks.endOwn(context);
    }

    /** One of the two waiting tasks gave up, or both at the same time. */
    private static void assertReleasedByTheCycleCheck(OwnerLocks locks, OwnerLocks.Lock x, OwnerLocks.Lock y) {
        assertTrue(locks.cycles() >= 1 && locks.cycles() <= 2, "cycles=" + locks.cycles());
        assertEquals(0, locks.timeouts());
        assertFalse(x.isLocked() || y.isLocked());
    }

    @Test
    void aLockStuckOutsideTheProtocolTimesOutInsteadOfStallingTheTask() throws Exception {
        OwnerLocks locks = new OwnerLocks(TimeUnit.MILLISECONDS.toNanos(20));
        OwnerLocks.Lock stuck = new OwnerLocks.Lock();
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);

        Thread holder = new Thread(() -> {
            assertTrue(stuck.tryLock());
            held.countDown();
            await(release);
            stuck.unlock();
        });
        holder.start();

        try {
            await(held);
            OwnerLocks.Lock own = new OwnerLocks.Lock();
            OwnerLocks.Context context = new OwnerLocks.Context();
            locks.beginOwn(context, own);
            locks.enterForeign(context, stuck);
            assertEquals(1, locks.timeouts());
            assertEquals(0, locks.cycles());
            assertFalse(stuck.isHeldByCurrentThread());
            // Must not unlock a lock it never got.
            locks.exitForeign(context);
            assertTrue(own.isHeldByCurrentThread() && stuck.isLocked());
            locks.endOwn(context);
        } finally {
            release.countDown();
            holder.join(10_000);
        }
    }

    @Test
    void multipleParkedWaitersAllWakeAndPreserveInterruptStatus() throws Exception {
        OwnerLocks locks = new OwnerLocks(TIMEOUT_NANOS);
        OwnerLocks.Lock shared = new OwnerLocks.Lock();
        int waiters = 6;
        CountDownLatch ownerReady = new CountDownLatch(1);
        CountDownLatch releaseOwner = new CountDownLatch(1);
        AtomicInteger completed = new AtomicInteger();
        AtomicInteger interruptedObserved = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(waiters + 1);
        try {
            Future<?> owner = pool.submit(() -> {
                assertTrue(shared.tryLock());
                // Reentrant hold must stay locked until final unlock.
                assertTrue(shared.tryLock());
                ownerReady.countDown();
                await(releaseOwner);
                shared.unlock();
                assertTrue(shared.isHeldByCurrentThread());
                shared.unlock();
            });
            await(ownerReady);

            CompletableFuture<Thread> firstWaiter = new CompletableFuture<>();
            List<Future<?>> jobs = new ArrayList<>();
            for (int i = 0; i < waiters; i++) {
                boolean first = i == 0;
                jobs.add(pool.submit(() -> {
                    if (first) {
                        firstWaiter.complete(Thread.currentThread());
                    }

                    OwnerLocks.Context context = new OwnerLocks.Context();
                    locks.enterForeign(context, shared);
                    try {
                        completed.incrementAndGet();
                    } finally {
                        locks.exitForeign(context);
                    }
                    if (first && Thread.interrupted()) {
                        interruptedObserved.incrementAndGet();
                    }
                }));
            }

            Thread waiter = firstWaiter.get(10, TimeUnit.SECONDS);
            spinUntil(shared::hasQueuedThreads, "waiters never queued");
            waiter.interrupt();
            releaseOwner.countDown();
            owner.get(10, TimeUnit.SECONDS);
            for (Future<?> job : jobs) {
                job.get(10, TimeUnit.SECONDS);
            }
        } finally {
            releaseOwner.countDown();
            pool.shutdownNow();
        }

        assertEquals(waiters, completed.get());
        assertEquals(1, interruptedObserved.get(), "interrupt status was not preserved across wait");
        assertEquals(0, locks.cycles() + locks.timeouts());
        assertFalse(shared.isLocked());
        assertFalse(shared.hasQueuedThreads());
    }

    @Test
    void tickThreadWorkersDetectCyclesViaContextWaitingFor() {
        OwnerLocks locks = new OwnerLocks(TIMEOUT_NANOS);
        OwnerLocks.Lock x = new OwnerLocks.Lock();
        OwnerLocks.Lock y = new OwnerLocks.Lock();
        CyclicBarrier bothHolding = new CyclicBarrier(2);
        AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();
        List<TickThread> workers = new ArrayList<>();

        for (int i = 0; i < 2; i++) {
            OwnerLocks.Lock first = i == 0 ? x : y;
            OwnerLocks.Lock second = i == 0 ? y : x;
            TickThread worker = new TickThread("OwnerLocksTest-Worker-" + i) {
                @Override
                public void run() {
                    OwnerLocks.Context own = new OwnerLocks.Context();
                    this.context = own;
                    try {
                        writeNested(locks, own, first, second, bothHolding);
                    } catch (Throwable t) {
                        failure.compareAndSet(null, t);
                    }
                }
            };
            worker.start();
            workers.add(worker);
        }

        for (TickThread worker : workers) {
            Threads.join(worker, Duration.ofSeconds(15));
        }
        assertNull(failure.get());
        assertReleasedByTheCycleCheck(locks, x, y);
    }
}
