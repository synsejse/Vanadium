package com.synsenetwork.vanadium.io

import java.nio.file.Path
import java.util.Collections
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class FileWritesTest {
    @Test
    fun serializesWritesToSamePathInFifoOrder() {
        val writes = FileWrites()
        val key = Path.of("/tmp/vanadium-player-io-fifo.dat").toAbsolutePath().normalize()
        try {
            val firstStarted = CountDownLatch(1)
            val releaseFirst = CountDownLatch(1)
            val order = Collections.synchronizedList(ArrayList<Int>())
            val active = AtomicInteger()
            val maxOverlap = AtomicInteger()

            val first = writes.enqueue(key, "write-1", {
                maxOverlap.accumulateAndGet(active.incrementAndGet(), ::maxOf)
                firstStarted.countDown()
                assertTrue(releaseFirst.await(5, TimeUnit.SECONDS))
                order.add(1)
                active.decrementAndGet()
            }, { error("unexpected: $it") })

            assertTrue(firstStarted.await(5, TimeUnit.SECONDS))
            var tail = first
            for (i in 2..5) {
                tail = writes.enqueue(key, "write-$i", {
                    maxOverlap.accumulateAndGet(active.incrementAndGet(), ::maxOf)
                    order.add(i)
                    active.decrementAndGet()
                }, { error("unexpected: $it") })
            }
            releaseFirst.countDown()
            tail.get(5, TimeUnit.SECONDS)

            assertEquals(listOf(1, 2, 3, 4, 5), order)
            assertEquals(1, maxOverlap.get(), "writes to the same path must never overlap")
            assertTrue(writes.isEmpty, "completed tail write should clean up pending map")
        } finally {
            writes.close()
        }
    }

    @Test
    fun runsDifferentPathsConcurrently() {
        val writes = FileWrites()
        val pathA = Path.of("/tmp/vanadium-player-a.dat").toAbsolutePath().normalize()
        val pathB = Path.of("/tmp/vanadium-player-b.dat").toAbsolutePath().normalize()
        try {
            val bothEntered = CountDownLatch(2)
            val f1 = writes.enqueue(pathA, "a", {
                bothEntered.countDown()
                assertTrue(bothEntered.await(5, TimeUnit.SECONDS))
            }, { error("unexpected: $it") })
            val f2 = writes.enqueue(pathB, "b", {
                bothEntered.countDown()
                assertTrue(bothEntered.await(5, TimeUnit.SECONDS))
            }, { error("unexpected: $it") })
            CompletableFuture.allOf(f1, f2).get(5, TimeUnit.SECONDS)
        } finally {
            writes.close()
        }
    }

    @Test
    fun isolatesErrorsAndContinuesSubsequentWrites() {
        val writes = FileWrites()
        val key = Path.of("/tmp/vanadium-player-err.dat").toAbsolutePath().normalize()
        try {
            val caught = AtomicReference<Throwable>()
            val secondRan = CountDownLatch(1)
            writes.enqueue(key, "boom", {
                throw IllegalStateException("disk full")
            }, { caught.set(it) })
            val second = writes.enqueue(key, "next", {
                secondRan.countDown()
            }, { error("unexpected: $it") })
            second.get(5, TimeUnit.SECONDS)
            assertTrue(secondRan.await(5, TimeUnit.SECONDS))
            assertNotNull(caught.get())
            assertEquals("disk full", caught.get().message)
        } finally {
            writes.close()
        }
    }

    @Test
    fun closingWritesWhatIsQueuedEvenIfInterrupted() {
        val writes = FileWrites()
        val release = CountDownLatch(1)
        val written = AtomicInteger()
        for (i in 1..5) {
            val key = Path.of("/tmp/vanadium-player-close-$i.dat").toAbsolutePath().normalize()
            writes.enqueue(key, "write-$i", {
                assertTrue(release.await(5, TimeUnit.SECONDS))
                written.incrementAndGet()
            }, { error("unexpected: $it") })
        }

        // They are more than the threads, and all wait until the queue is being closed.
        Thread.ofPlatform().daemon().start {
            while (!writes.isClosed) Thread.onSpinWait()
            release.countDown()
        }
        Thread.currentThread().interrupt()
        try {
            writes.close()
        } finally {
            assertTrue(Thread.interrupted(), "closing swallowed the interruption")
        }
        assertEquals(5, written.get())
    }
}
