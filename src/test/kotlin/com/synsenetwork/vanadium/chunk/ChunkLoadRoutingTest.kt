package com.synsenetwork.vanadium.chunk

import com.synsenetwork.vanadium.tick.WorkerPool
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.function.ThrowingSupplier
import java.time.Duration
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.Supplier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The routing of [ParallelChunkCache]'s misses, which [routeLoad] repeats without Minecraft types: a wave helper
 * hands a lookup that only the server thread can finish to the wave's caller with [WorkerPool.callOnWaveCaller], and
 * the caller serves it between its own tasks and while it waits for the tail, so the wave cannot deadlock on it.
 */
class ChunkLoadRoutingTest {
    private fun <T> routeLoad(work: Supplier<T>): T =
        if (WorkerPool.isWorkerThread()) WorkerPool.callOnWaveCaller(work) else work.get()

    /** A chunk that, as with C2ME, only the server thread can finish loading; elsewhere a load waits for it. */
    private class ServerOnlyChunk {
        @Volatile
        var server: Thread? = null
        val chunk = Any()
        val loads = ConcurrentLinkedQueue<Thread>()
        val finished = CountDownLatch(1)
        val loadingOffServer = CountDownLatch(1)

        val load = Supplier {
            val thread = Thread.currentThread()
            loads.add(thread)
            if (thread === server) {
                finished.countDown()
            } else {
                loadingOffServer.countDown()
                check(finished.await(STUCK_SECONDS, TimeUnit.SECONDS)) {
                    "${thread.name} waited for a load that only the server thread can finish"
                }
            }
            chunk
        }

        fun workerAsked(): Boolean = WorkerPool.callerHasRequests() || loadingOffServer.count == 0L
    }

    @Test
    fun workerAndServerThreadLoadTheSameChunkInOneWave() {
        val system = ServerOnlyChunk()
        val results = ConcurrentHashMap<String, Any>()
        val start = CyclicBarrier(2)
        val task = Runnable {
            start.await(STUCK_SECONDS, TimeUnit.SECONDS)
            if (WorkerPool.isWorkerThread()) {
                results["worker"] = routeLoad(system.load)
            } else {
                awaitTrue("the worker's lookup") { system.workerAsked() }
                results["server"] = routeLoad(system.load)
            }
        }
        runOnServerThread(system) { pool -> pool.runWave(listOf(task, task)) }
        assertSame(system.chunk, results["worker"])
        assertSame(system.chunk, results["server"])
        assertTrue(system.loads.all { it === system.server }, "a load ran off the server thread: ${system.loads}")
    }

    @Test
    fun workerLoadIsServedWhileTheCallerWaitsForTheTail() {
        val system = ServerOnlyChunk()
        val result = AtomicBoolean()
        val start = CyclicBarrier(2)
        val task = Runnable {
            start.await(STUCK_SECONDS, TimeUnit.SECONDS)
            if (WorkerPool.isWorkerThread()) result.set(routeLoad(system.load) === system.chunk)
        }
        runOnServerThread(system) { pool -> pool.runWave(listOf(task, task)) }
        assertTrue(result.get())
        assertEquals(listOf(system.server), system.loads.toList(), "the load did not run once, on the server thread")
    }

    @Test
    fun callerServesRequestsBetweenItsOwnTasks() {
        val system = ServerOnlyChunk()
        val callerTasks = AtomicInteger()
        val servedBeforeSecondTask = AtomicBoolean()
        val callerSecond = CountDownLatch(1)
        val workerAsked = AtomicBoolean()
        val start = CyclicBarrier(2)
        val claims = AtomicInteger()
        val task = Runnable {
            if (claims.getAndIncrement() < 2) start.await(STUCK_SECONDS, TimeUnit.SECONDS)
            if (WorkerPool.isWorkerThread()) {
                if (workerAsked.compareAndSet(false, true)) {
                    routeLoad(system.load)
                } else {
                    callerSecond.await(STUCK_SECONDS, TimeUnit.SECONDS)
                }
                return@Runnable
            }
            when (callerTasks.getAndIncrement()) {
                0 -> awaitTrue("the worker's lookup") { system.workerAsked() }
                1 -> {
                    servedBeforeSecondTask.set(system.finished.count == 0L)
                    callerSecond.countDown()
                }
            }
        }
        runOnServerThread(system) { pool -> pool.runWave(List(8) { task }) }
        assertTrue(callerTasks.get() >= 2, "the caller ran ${callerTasks.get()} tasks")
        assertTrue(servedBeforeSecondTask.get(), "the caller ran its next task before serving the waiting worker")
        assertEquals(listOf(system.server), system.loads.toList())
    }

    private data class Ran(val what: String, val onServer: Boolean)

    private inner class ReentrantLoads {
        @Volatile
        var server: Thread? = null
        val trace: MutableList<Ran> = Collections.synchronizedList(ArrayList())

        fun <T> load(what: String, body: () -> T): T = routeLoad(Supplier {
            trace += Ran(what, Thread.currentThread() === server)
            body()
        })
    }

    @Test
    fun aWorkersLoadDuringTheServerThreadsLoadRunsOnTheServerThreadAfterIt() {
        val system = ReentrantLoads()
        val insideA = CountDownLatch(1)
        val start = CyclicBarrier(2)
        val task = Runnable {
            start.await(STUCK_MILLIS, TimeUnit.MILLISECONDS)
            if (WorkerPool.isWorkerThread()) {
                check(insideA.await(STUCK_MILLIS, TimeUnit.MILLISECONDS)) { "the server thread never loaded A" }
                check(system.load("C") { system.load("D") { "d" } } == "d")
            } else {
                system.load("A") {
                    insideA.countDown()
                    awaitTrue("the worker's request") { WorkerPool.callerHasRequests() }
                    system.load("B") {}
                    system.trace += Ran("A done", true)
                }
            }
        }
        onServerThread(system) { WorkerPool(1).use { pool -> pool.runWave(listOf(task, task)) } }
        assertEquals(listOf("A", "B", "A done", "C", "D").map { Ran(it, true) }, system.trace)
    }

    private fun runOnServerThread(system: ServerOnlyChunk, wave: (WorkerPool) -> Unit) {
        WorkerPool(1).use { pool ->
            assertTimeoutPreemptively(Duration.ofSeconds(WAVE_SECONDS)) {
                system.server = Thread.currentThread()
                wave(pool)
            }
        }
    }

    private fun <T> onServerThread(system: ReentrantLoads, body: () -> T): T =
        assertTimeoutPreemptively(Duration.ofSeconds(WAVE_SECONDS), ThrowingSupplier {
            system.server = Thread.currentThread()
            body()
        })

    private fun awaitTrue(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(STUCK_SECONDS)
        while (!condition()) {
            check(System.nanoTime() < deadline) { "timed out waiting for $what" }
            Thread.onSpinWait()
        }
    }

    private companion object {
        const val STUCK_SECONDS = 3L
        const val STUCK_MILLIS = 3_000L
        const val WAVE_SECONDS = 20L
    }
}
