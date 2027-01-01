package com.synsenetwork.vanadium.column;

import com.synsenetwork.vanadium.live.Threads;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Owners that ask for sections at the same time as each other and as the host serves them. */
@Timeout(60)
final class CaptureRaceTest {
    private static final long LIMIT_SECONDS = 30;
    private static final Duration LIMIT = Duration.ofSeconds(LIMIT_SECONDS);

    private final AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();
    private final TurnPool pool = new TurnPool(2, 64, 1, (handle, thrown) -> this.failure.set(thrown));

    @AfterEach
    void closePool() {
        this.pool.close();
        assertNull(this.failure.get());
    }

    /** An owner that retires in its first turn, which opens the gate. */
    private TurnHandle owner(CountDownLatch woken) {
        TurnHandle handle = this.pool.admit(TurnPriority.ORDINARY, 0, (self, worker) -> {
            self.retire();
            woken.countDown();
        });
        assertNotNull(handle);
        return handle;
    }

    private static long farDeadline() {
        return System.nanoTime() + LIMIT.toNanos();
    }

    /** What is asked for while the host copies belongs to the next pump, and who asks doesn't wait for the host. */
    @Test
    void aHeldCaptureHoldsUpNobodyWhoAsks() throws Exception {
        CaptureRequests requests = new CaptureRequests(2);
        CountDownLatch first = new CountDownLatch(1);
        Semaphore second = new Semaphore(0);
        TurnHandle later = this.pool.admit(TurnPriority.ORDINARY, 0, (handle, worker) -> second.release());
        assertNotNull(later);
        assertTrue(requests.request(-1, this.owner(first)));

        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CompletableFuture<Void> serving = CompletableFuture.runAsync(() -> requests.serve(section -> {
            entered.countDown();
            Threads.await(release);
            return true;
        }, farDeadline()));
        try {
            Threads.await(entered);
            assertTrue(requests.request(-1, later));
            assertTrue(requests.request(0, null));
            assertTrue(requests.request(-1, later));
            assertFalse(requests.request(1, null), "there is room for two");
        } finally {
            release.countDown();
        }
        serving.get(LIMIT_SECONDS, TimeUnit.SECONDS);
        Threads.await(first);
        assertEquals(0, second.availablePermits(), "the section was asked for after the capture began");

        List<Long> captured = new ArrayList<>();
        requests.serve(captured::add, farDeadline());
        assertEquals(List.of(-1L, 0L), captured);
        assertTrue(second.tryAcquire(LIMIT_SECONDS, TimeUnit.SECONDS), "the owner had no turn");
    }

    @Test
    void ownersThatAskTogetherShareOneCapture() {
        int owners = 4;
        int rounds = 300;
        // Each of them may take room for a moment before it finds the others' request.
        CaptureRequests requests = new CaptureRequests(owners);
        List<Long> captured = new ArrayList<>();
        CyclicBarrier barrier = new CyclicBarrier(owners);
        Threads.runTogether(owners, LIMIT, thread -> {
            for (int round = 0; round < rounds; round++) {
                CountDownLatch woken = new CountDownLatch(1);
                TurnHandle owner = this.owner(woken);
                Threads.await(barrier);
                assertTrue(requests.request(-round, owner));
                assertTrue(requests.request(-round, owner));

                Threads.await(barrier);
                if (thread == 0) {
                    requests.serve(captured::add, farDeadline());
                }
                Threads.await(woken);
            }
        });

        assertEquals(rounds, captured.size());
        for (int round = 0; round < rounds; round++) {
            assertEquals(-round, captured.get(round));
        }
        assertAllRoomIsFree(requests, owners);
    }

    /** An owner comes before, during or after the capture, and has a turn each time. */
    @Test
    void whoAsksWhileTheHostServesIsNotForgotten() {
        int threads = 4;
        int rounds = 500;
        CaptureRequests requests = new CaptureRequests(threads);
        CyclicBarrier barrier = new CyclicBarrier(threads);
        Threads.runTogether(threads, LIMIT, thread -> {
            for (int round = 0; round < rounds; round++) {
                CountDownLatch woken = new CountDownLatch(1);
                TurnHandle owner = this.owner(woken);
                if (thread == 0) {
                    requests.request(0, owner);
                }

                Threads.await(barrier);
                if (thread == 0) {
                    requests.serve(_ -> true, farDeadline());
                } else {
                    assertTrue(requests.request(0, owner));
                }

                // For those that asked after the section was taken from the queue.
                Threads.await(barrier);
                if (thread == 0) {
                    requests.serve(_ -> true, farDeadline());
                }
                Threads.await(woken, "an owner was forgotten");
            }
        });
        assertAllRoomIsFree(requests, threads);
    }

    private static void assertAllRoomIsFree(CaptureRequests requests, int capacity) {
        for (int i = 0; i < capacity; i++) {
            assertTrue(requests.request(1 + i, null), "a request that was served still takes room");
        }
        assertFalse(requests.request(1 + capacity, null));
    }
}
