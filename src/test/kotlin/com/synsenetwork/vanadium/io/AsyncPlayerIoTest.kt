package com.synsenetwork.vanadium.io

import java.nio.file.Path
import java.util.Collections
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class AsyncPlayerIoTest {
    private fun ioPool() = Executors.newFixedThreadPool(2) { task ->
        AsyncPlayerIo.PlayerIoThread(task, "Vanadium-PlayerIO-Test")
    }

    @Test
    fun serializesWritesToSamePathInFifoOrder() {
        val pool = ioPool()
        val pending = ConcurrentHashMap<Path, CompletableFuture<Void>>()
        val key = Path.of("/tmp/vanadium-player-io-fifo.dat").toAbsolutePath().normalize()
        try {
            val firstStarted = CountDownLatch(1)
            val releaseFirst = CountDownLatch(1)
            val order = Collections.synchronizedList(ArrayList<Int>())
            val active = AtomicInteger()
            val maxOverlap = AtomicInteger()

            val first = AsyncPlayerIo.enqueueSerialized(pool, pending, key, "write-1", {
                assertTrue(AsyncPlayerIo.isIoThread())
                maxOverlap.accumulateAndGet(active.incrementAndGet(), ::maxOf)
                firstStarted.countDown()
                assertTrue(releaseFirst.await(5, TimeUnit.SECONDS))
                order.add(1)
                active.decrementAndGet()
            }, { error("unexpected: $it") })

            assertTrue(firstStarted.await(5, TimeUnit.SECONDS))
            var tail = first
            for (i in 2..5) {
                tail = AsyncPlayerIo.enqueueSerialized(pool, pending, key, "write-$i", {
                    maxOverlap.accumulateAndGet(active.incrementAndGet(), ::maxOf)
                    order.add(i)
                    active.decrementAndGet()
                }, { error("unexpected: $it") })
            }
            releaseFirst.countDown()
            tail.get(5, TimeUnit.SECONDS)

            assertEquals(listOf(1, 2, 3, 4, 5), order)
            assertEquals(1, maxOverlap.get(), "writes to the same path must never overlap")
            assertTrue(pending.isEmpty(), "completed tail write should clean up pending map")
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun runsDifferentPathsConcurrently() {
        val pool = ioPool()
        val pending = ConcurrentHashMap<Path, CompletableFuture<Void>>()
        val pathA = Path.of("/tmp/vanadium-player-a.dat").toAbsolutePath().normalize()
        val pathB = Path.of("/tmp/vanadium-player-b.dat").toAbsolutePath().normalize()
        try {
            val bothEntered = CountDownLatch(2)
            val f1 = AsyncPlayerIo.enqueueSerialized(pool, pending, pathA, "a", {
                bothEntered.countDown()
                assertTrue(bothEntered.await(5, TimeUnit.SECONDS))
            }, { error("unexpected: $it") })
            val f2 = AsyncPlayerIo.enqueueSerialized(pool, pending, pathB, "b", {
                bothEntered.countDown()
                assertTrue(bothEntered.await(5, TimeUnit.SECONDS))
            }, { error("unexpected: $it") })
            CompletableFuture.allOf(f1, f2).get(5, TimeUnit.SECONDS)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun isolatesErrorsAndContinuesSubsequentWrites() {
        val pool = ioPool()
        val pending = ConcurrentHashMap<Path, CompletableFuture<Void>>()
        val key = Path.of("/tmp/vanadium-player-err.dat").toAbsolutePath().normalize()
        try {
            val caught = AtomicReference<Throwable>()
            val secondRan = CountDownLatch(1)
            AsyncPlayerIo.enqueueSerialized(pool, pending, key, "boom", {
                throw IllegalStateException("disk full")
            }, { caught.set(it) })
            val second = AsyncPlayerIo.enqueueSerialized(pool, pending, key, "next", {
                secondRan.countDown()
            }, { error("unexpected: $it") })
            second.get(5, TimeUnit.SECONDS)
            assertTrue(secondRan.await(5, TimeUnit.SECONDS))
            assertNotNull(caught.get())
            assertEquals("disk full", caught.get().message)
        } finally {
            pool.shutdownNow()
        }
    }
}
