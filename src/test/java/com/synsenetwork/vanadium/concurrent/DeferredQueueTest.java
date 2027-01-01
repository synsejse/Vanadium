package com.synsenetwork.vanadium.concurrent;

import com.synsenetwork.vanadium.live.Threads;
import com.synsenetwork.vanadium.tick.WorkerPool;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static com.synsenetwork.vanadium.live.Threads.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

final class DeferredQueueTest {
    /** Counts how often each item is applied, on whatever thread. */
    private static final class Applied implements Consumer<Integer> {
        private final Map<Integer, Integer> counts = new ConcurrentHashMap<>();

        @Override
        public void accept(Integer item) {
            this.counts.merge(item, 1, Integer::sum);
        }

        /** Exactly the items {@code from} until {@code to} have been applied. */
        private void assertEachOnce(int from, int to) {
            Map<Integer, Integer> expected = new HashMap<>();
            for (int item = from; item < to; item++) {
                expected.put(item, 1);
            }
            assertEquals(expected, this.counts, "how often each item was applied");
        }
    }

    @Test
    void fewItemsApplyInlineWithoutAWave() {
        DeferredQueue<Integer> queue = new DeferredQueue<>(4, 100);
        CountDownLatch release = new CountDownLatch(1);
        List<Thread> threads = fill(queue, 3, 10, release);
        Applied inline = new Applied();
        int rounds = queue.drain(inline, _ -> fail("parallel apply for a small drain"),
                _ -> fail("wave for a small drain"));
        finish(threads, release);
        assertEquals(0, rounds);
        inline.assertEachOnce(0, 30);
        assertEquals(0, queue.pending());
        // A second drain finds nothing: the lists were emptied, not re-applied.
        assertEquals(0, queue.drain(item -> fail("re-applied " + item), item -> fail("re-applied " + item), null));
    }

    /**
     * Adds {@code perThread} items from each of {@code threads} threads, as wave tasks would, and waits for them. The
     * threads live until they are released.
     */
    private static List<Thread> fill(DeferredQueue<Integer> queue, int threads, int perThread, CountDownLatch release) {
        CountDownLatch added = new CountDownLatch(threads);
        List<Thread> workers = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            int first = i * perThread;
            Thread worker = new Thread(() -> {
                DeferredQueue.Local<Integer> local = queue.register(Thread.currentThread());
                for (int item = first; item < first + perThread; item++) {
                    local.add(item);
                }
                added.countDown();
                await(release, "nobody released the thread");
            });
            worker.start();
            workers.add(worker);
        }
        await(added, "adding threads timed out");
        return workers;
    }

    private static void finish(List<Thread> threads, CountDownLatch release) {
        release.countDown();
        for (Thread thread : threads) {
            Threads.join(thread, Duration.ofSeconds(10));
        }
    }

    @Test
    void manyItemsApplyAsOneWaveOfSlices() {
        DeferredQueue<Integer> queue = new DeferredQueue<>(8, 50);
        CountDownLatch release = new CountDownLatch(1);
        List<Thread> threads = fill(queue, 4, 30, release);
        Applied parallel = new Applied();
        List<Integer> sliceCounts = new ArrayList<>();
        try (WorkerPool pool = new WorkerPool(3)) {
            int rounds = queue.drain(_ -> fail("inline apply for a large drain"), parallel, slices -> {
                sliceCounts.add(slices.size());
                pool.runWave(slices);
            });
            assertEquals(1, rounds);
        }
        finish(threads, release);
        parallel.assertEachOnce(0, 120);
        assertEquals(List.of(4 * 4), sliceCounts, "four lists of 30 make four slices each");
    }

    @Test
    void withoutAPoolEveryRoundIsInline() {
        DeferredQueue<Integer> queue = new DeferredQueue<>(8, 10);
        CountDownLatch release = new CountDownLatch(1);
        List<Thread> threads = fill(queue, 2, 40, release);
        Applied inline = new Applied();
        assertEquals(0, queue.drain(inline, _ -> fail("parallel apply without a pool"), null));
        finish(threads, release);
        inline.assertEachOnce(0, 80);
    }

    /** Applying an item may defer another (a push whose override pushes someone else): it lands in a later round. */
    @Test
    void itemsDeferredWhileApplyingApplyInALaterRound() {
        DeferredQueue<Integer> queue = new DeferredQueue<>(4, 40);
        CountDownLatch release = new CountDownLatch(1);
        List<Thread> threads = fill(queue, 2, 40, release);
        ThreadLocal<DeferredQueue.Local<Integer>> locals =
                ThreadLocal.withInitial(() -> queue.register(Thread.currentThread()));
        Applied parallel = new Applied();
        Applied inline = new Applied();
        try (WorkerPool pool = new WorkerPool(3)) {
            int rounds = queue.drain(inline, item -> {
                parallel.accept(item);
                if (item < 20) {
                    locals.get().add(1_000 + item);
                }
            }, pool::runWave);
            assertEquals(1, rounds, "20 follow-up items are below the parallel threshold");
        }
        finish(threads, release);
        parallel.assertEachOnce(0, 80);
        inline.assertEachOnce(1_000, 1_020);
        assertEquals(0, queue.pending());
    }

    @Test
    void parallelRoundsAreBounded() {
        DeferredQueue<Integer> queue = new DeferredQueue<>(2, 4);
        DeferredQueue.Local<Integer> local = queue.register(null);
        for (int item = 0; item < 8; item++) {
            local.add(item);
        }
        AtomicInteger inlineApplied = new AtomicInteger();
        // Every item defers another forever in parallel rounds; inline application ends it.
        int rounds = queue.drain(_ -> inlineApplied.incrementAndGet(), local::add,
                slices -> slices.forEach(Runnable::run));
        assertEquals(4, rounds);
        assertEquals(8, inlineApplied.get());
        assertEquals(0, queue.pending());
    }

    @Test
    void listsOfFinishedThreadsArePruned() {
        DeferredQueue<Integer> queue = new DeferredQueue<>();
        DeferredQueue.Local<Integer> caller = queue.register(null);
        CountDownLatch release = new CountDownLatch(1);
        finish(fill(queue, 3, 1, release), release);
        assertEquals(4, queue.registered());

        Applied inline = new Applied();
        // Takes their items, leaving the lists empty.
        queue.drain(inline, _ -> fail("parallel"), null);
        // Prunes the empty lists of dead threads.
        queue.drain(inline, _ -> fail("parallel"), null);
        inline.assertEachOnce(0, 3);
        assertEquals(1, queue.registered(), "only the caller's list remains");

        caller.add(7);
        queue.drain(inline, _ -> fail("parallel"), null);
        assertTrue(inline.counts.containsKey(7));
    }
}
