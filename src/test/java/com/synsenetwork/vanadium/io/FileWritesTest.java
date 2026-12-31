package com.synsenetwork.vanadium.io;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static com.synsenetwork.vanadium.live.Threads.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

final class FileWritesTest {
    /** For writes that must not fail. */
    private static final Consumer<Throwable> UNEXPECTED = failure -> fail("unexpected: " + failure);

    @Test
    void serializesWritesToSamePathInFifoOrder() throws Exception {
        Path key = Path.of("/tmp/vanadium-player-io-fifo.dat").toAbsolutePath().normalize();
        try (FileWrites writes = new FileWrites()) {
            CountDownLatch firstStarted = new CountDownLatch(1);
            CountDownLatch releaseFirst = new CountDownLatch(1);
            List<Integer> order = Collections.synchronizedList(new ArrayList<>());
            AtomicInteger active = new AtomicInteger();
            AtomicInteger maxOverlap = new AtomicInteger();
            CompletableFuture<Void> tail = writes.enqueue(key, "write-1", () -> {
                maxOverlap.accumulateAndGet(active.incrementAndGet(), Math::max);
                firstStarted.countDown();
                await(releaseFirst);
                order.add(1);
                active.decrementAndGet();
            }, UNEXPECTED);

            await(firstStarted);
            for (int i = 2; i <= 5; i++) {
                int number = i;
                tail = writes.enqueue(key, "write-" + number, () -> {
                    maxOverlap.accumulateAndGet(active.incrementAndGet(), Math::max);
                    order.add(number);
                    active.decrementAndGet();
                }, UNEXPECTED);
            }
            releaseFirst.countDown();
            tail.get(5, TimeUnit.SECONDS);

            assertEquals(List.of(1, 2, 3, 4, 5), order);
            assertEquals(1, maxOverlap.get(), "writes to the same path must never overlap");
            assertTrue(writes.isEmpty(), "completed tail write should clean up pending map");
        }
    }

    @Test
    void runsDifferentPathsConcurrently() throws Exception {
        Path pathA = Path.of("/tmp/vanadium-player-a.dat").toAbsolutePath().normalize();
        Path pathB = Path.of("/tmp/vanadium-player-b.dat").toAbsolutePath().normalize();
        try (FileWrites writes = new FileWrites()) {
            CountDownLatch bothEntered = new CountDownLatch(2);
            FileWrites.Write meetTheOther = () -> {
                bothEntered.countDown();
                await(bothEntered);
            };
            CompletableFuture<Void> first = writes.enqueue(pathA, "a", meetTheOther, UNEXPECTED);
            CompletableFuture<Void> second = writes.enqueue(pathB, "b", meetTheOther, UNEXPECTED);
            CompletableFuture.allOf(first, second).get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void isolatesErrorsAndContinuesSubsequentWrites() throws Exception {
        Path key = Path.of("/tmp/vanadium-player-err.dat").toAbsolutePath().normalize();
        try (FileWrites writes = new FileWrites()) {
            AtomicReference<@Nullable Throwable> caught = new AtomicReference<>();
            CountDownLatch secondRan = new CountDownLatch(1);
            writes.enqueue(key, "boom", () -> {
                throw new IllegalStateException("disk full");
            }, caught::set);
            CompletableFuture<Void> second = writes.enqueue(key, "next", secondRan::countDown, UNEXPECTED);
            second.get(5, TimeUnit.SECONDS);
            await(secondRan);
            assertNotNull(caught.get());
            assertEquals("disk full", caught.get().getMessage());
        }
    }

    @Test
    void closingWritesWhatIsQueuedEvenIfInterrupted() {
        FileWrites writes = new FileWrites();
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger written = new AtomicInteger();
        for (int i = 1; i <= 5; i++) {
            Path path = Path.of("/tmp/vanadium-player-close-" + i + ".dat").toAbsolutePath().normalize();
            writes.enqueue(path, "write-" + i, () -> {
                await(release);
                written.incrementAndGet();
            }, UNEXPECTED);
        }

        // They are more than the threads, and all wait until the queue is being closed.
        Thread.ofPlatform().daemon().start(() -> {
            while (!writes.isClosed()) {
                Thread.onSpinWait();
            }
            release.countDown();
        });
        Thread.currentThread().interrupt();
        try {
            writes.close();
        } finally {
            assertTrue(Thread.interrupted(), "closing swallowed the interruption");
        }
        assertEquals(5, written.get());
    }
}
