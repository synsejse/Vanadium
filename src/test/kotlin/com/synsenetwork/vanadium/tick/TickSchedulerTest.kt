package com.synsenetwork.vanadium.tick

import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class TickSchedulerTest {
    @Test
    fun runsEveryEnqueuedTaskExactlyOnce() {
        val pool = WorkerPool(4)
        val scheduler = TickScheduler(pool, 8)
        val counts = ConcurrentHashMap<String, Int>()
        scheduler.begin(Stage.CHUNK)
        for (x in 0 until 16) for (z in 0 until 16) {
            scheduler.enqueue(Stage.CHUNK, x, z, { counts.merge("$x,$z", 1, Int::plus) }, null)
        }
        scheduler.run(Stage.CHUNK)
        assertEquals(256, counts.size)
        assertTrue(counts.values.all { it == 1 })
        pool.close()
    }

    @Test
    fun runClearsStageSoNextTickStartsFresh() {
        val pool = WorkerPool(2)
        val scheduler = TickScheduler(pool, 8)
        var runs = 0
        scheduler.begin(Stage.CHUNK)
        scheduler.enqueue(Stage.CHUNK, 0, 0, { runs++ }, null)
        scheduler.run(Stage.CHUNK)
        scheduler.run(Stage.CHUNK) // nothing queued this time
        assertEquals(1, runs)
        pool.close()
    }

    @Test
    fun wavesNeverRunChunksWithinIsolationTogether() {
        val pool = WorkerPool(8)
        val scheduler = TickScheduler(pool, 1)
        val size = 12
        val running = Array(size) { Array(size) { AtomicInteger() } }
        val violations = AtomicInteger()
        val executed = AtomicInteger()
        fun tasksAt(x: Int, z: Int, round: Int) = 1 + (x * 7 + z * 3 + round) % 4
        repeat(40) { round ->
            scheduler.begin(Stage.BLOCK_ENTITY)
            for (x in 0 until size) for (z in 0 until size) repeat(tasksAt(x, z, round)) {
                scheduler.enqueue(Stage.BLOCK_ENTITY, x, z, {
                    running[x][z].incrementAndGet()
                    for (dx in -1..1) for (dz in -1..1) {
                        val nx = x + dx
                        val nz = z + dz
                        if ((dx != 0 || dz != 0) && nx in 0 until size && nz in 0 until size && running[nx][nz].get() > 0) {
                            violations.incrementAndGet()
                        }
                    }
                    Thread.onSpinWait()
                    executed.incrementAndGet()
                    running[x][z].decrementAndGet()
                }, null)
            }
            scheduler.run(Stage.BLOCK_ENTITY)
        }
        val expected = (0 until 40).sumOf { round -> (0 until size).sumOf { x -> (0 until size).sumOf { z -> tasksAt(x, z, round) } } }
        assertEquals(expected, executed.get())
        assertEquals(0, violations.get(), "chunks within isolation overlapped")
        pool.close()
    }

    @Test
    fun heavyRegionsSwitchToClaimingAndKeepIsolation() {
        val pool = WorkerPool(6)
        val scheduler = TickScheduler(pool, 1)
        val size = 6
        val running = Array(size) { Array(size) { AtomicInteger() } }
        val violations = AtomicInteger()
        val executed = AtomicInteger()
        repeat(6) {
            scheduler.begin(Stage.BLOCK_ENTITY)
            for (x in 0 until size) for (z in 0 until size) {
                scheduler.enqueue(Stage.BLOCK_ENTITY, x, z, {
                    running[x][z].incrementAndGet()
                    for (dx in -1..1) for (dz in -1..1) {
                        val nx = x + dx
                        val nz = z + dz
                        if ((dx != 0 || dz != 0) && nx in 0 until size && nz in 0 until size && running[nx][nz].get() > 0) {
                            violations.incrementAndGet()
                        }
                    }
                    // Heavy enough that, once measured, regions run by dynamic claiming.
                    val until = System.nanoTime() + 150_000
                    while (System.nanoTime() < until) Thread.onSpinWait()
                    executed.incrementAndGet()
                    running[x][z].decrementAndGet()
                }, null)
            }
            scheduler.run(Stage.BLOCK_ENTITY)
        }
        assertEquals(6 * size * size, executed.get())
        assertEquals(0, violations.get(), "chunks within isolation overlapped")
        pool.close()
    }

    @Test
    fun wavesKeepEnqueueOrderWithinChunks() {
        val pool = WorkerPool(4)
        val scheduler = TickScheduler(pool, 2)
        val seen = List(9) { Collections.synchronizedList(ArrayList<Int>()) }
        scheduler.begin(Stage.CHUNK)
        for (i in 0 until 50) for (c in 0 until 9) {
            scheduler.enqueue(Stage.CHUNK, (c % 3) * 2, (c / 3) * 2, { seen[c].add(i) }, null)
        }
        scheduler.run(Stage.CHUNK)
        for (values in seen) assertEquals((0 until 50).toList(), values)
        pool.close()
    }

    @Test
    fun participantsFollowEstimatedWork() {
        WorkerPool(15).use { pool ->
            val scheduler = TickScheduler(pool, 1, participantCostNanos = 2_000.0)
            assertEquals(16, scheduler.participants(1000, 0.0), "unknown cost must use every worker")
            assertEquals(3, scheduler.participants(3, 0.0))
            assertEquals(1, scheduler.participants(1000, 1_000.0), "a wave cheaper than one thread's cost runs inline")
            assertEquals(10, scheduler.participants(1000, 200_000.0))
            assertEquals(4, scheduler.participants(4, 200_000.0), "never more participants than tasks")
            assertEquals(16, scheduler.participants(1000, 1e9), "never more participants than threads")
            assertEquals(16, TickScheduler(pool, 1, participantCostNanos = 0.0).participants(1000, 1_000.0))
            // Every slice grows with the wave: twice the participants for four times the work.
            assertEquals(2 * scheduler.participants(1000, 50_000.0), scheduler.participants(1000, 200_000.0))
        }
    }

    @Test
    fun flatWavesGetNoMoreThreadsThanFinishWhileTheLongestTaskRuns() {
        WorkerPool(35).use { pool ->
            val scheduler = TickScheduler(pool, 1, participantCostNanos = 1.0, criticalPathShare = 0.8)
            assertEquals(36, scheduler.flatParticipants(600, 60e6, 0.0), "unknown longest task: every worker")
            // 60 ms with a 2.5 ms task: the other 57.5 ms over 2 ms slices is 29 threads, plus the one running it.
            assertEquals(30, scheduler.flatParticipants(600, 60e6, 2.5e6))
            // Short tasks (a balanced wave) bound nothing.
            assertEquals(36, scheduler.flatParticipants(4096, 60e6, 50_000.0))
            // A task nearly as long as the whole wave: one more thread runs what is left; the whole wave, none.
            assertEquals(2, scheduler.flatParticipants(600, 60e6, 50e6))
            assertEquals(1, scheduler.flatParticipants(600, 60e6, 60e6))
            // The work estimate still bounds first.
            assertEquals(1, TickScheduler(pool, 1, participantCostNanos = 1e9).flatParticipants(600, 60e6, 2.5e6))
            assertEquals(36, TickScheduler(pool, 1, participantCostNanos = 1.0, criticalPathShare = 0.0)
                .flatParticipants(600, 60e6, 2.5e6), "a share of 0 never bounds")
        }
    }

    @Test
    fun cheapMeasuredWavesRunOnTheCaller() {
        WorkerPool(4).use { pool ->
            // Involving a thread "costs" a second, so any measured wave runs inline; the first is unmeasured.
            val scheduler = TickScheduler(pool, 1, participantCostNanos = 1e9)
            fun regionWave(gate: CountDownLatch?): Set<Thread> {
                val threads = ConcurrentHashMap.newKeySet<Thread>()
                scheduler.begin(Stage.BLOCK_ENTITY)
                for (i in 0 until 5) scheduler.enqueue(Stage.BLOCK_ENTITY, i * 4, 0, {
                    threads.add(Thread.currentThread())
                    if (gate != null) {
                        gate.countDown()
                        check(gate.await(5, TimeUnit.SECONDS)) { "the unmeasured wave did not use every worker" }
                    }
                }, null)
                scheduler.run(Stage.BLOCK_ENTITY)
                return threads
            }
            assertEquals(5, regionWave(CountDownLatch(5)).size)
            assertEquals(setOf(Thread.currentThread()), regionWave(null))

            fun flatWave(gate: CountDownLatch?): Set<Thread> {
                val threads = ConcurrentHashMap.newKeySet<Thread>()
                scheduler.runFlat(Stage.ENTITY, List(5) {
                    Runnable {
                        threads.add(Thread.currentThread())
                        if (gate != null) {
                            gate.countDown()
                            check(gate.await(5, TimeUnit.SECONDS)) { "the unmeasured flat wave did not use every worker" }
                        }
                    }
                })
                return threads
            }
            assertEquals(5, flatWave(CountDownLatch(5)).size)
            assertEquals(setOf(Thread.currentThread()), flatWave(null))

            fun preparation(gate: CountDownLatch?): Set<Thread> {
                val threads = ConcurrentHashMap.newKeySet<Thread>()
                scheduler.prepare(PreparationKind.SPAWN_COUNTS, List(5) {
                    Runnable {
                        threads.add(Thread.currentThread())
                        if (gate != null) {
                            gate.countDown()
                            check(gate.await(5, TimeUnit.SECONDS)) { "the unmeasured preparation did not use every worker" }
                        }
                    }
                })
                return threads
            }
            assertEquals(5, preparation(CountDownLatch(5)).size)
            assertEquals(setOf(Thread.currentThread()), preparation(null))
        }
    }

    @Test
    fun expensiveMeasuredWavesKeepEveryWorker() {
        WorkerPool(3).use { pool ->
            val scheduler = TickScheduler(pool, 1, participantCostNanos = 1.0)
            repeat(3) {
                val gate = CountDownLatch(4)
                val threads = ConcurrentHashMap.newKeySet<Thread>()
                scheduler.begin(Stage.BLOCK_ENTITY)
                for (i in 0 until 4) scheduler.enqueue(Stage.BLOCK_ENTITY, i * 4, 0, {
                    threads.add(Thread.currentThread())
                    gate.countDown()
                    check(gate.await(5, TimeUnit.SECONDS)) { "a measured wave dropped a worker" }
                    Thread.sleep(1)
                }, null)
                scheduler.run(Stage.BLOCK_ENTITY)
                assertEquals(4, threads.size)
            }
        }
    }

    /** Runs [regions] separate tasks in [stage] and returns the threads they ran on and the most that overlapped. */
    private fun regionWave(scheduler: TickScheduler, stage: Stage, regions: Int, gate: CountDownLatch?,
                           nanos: Long = 0, inside: () -> Unit = {}): Pair<Set<Thread>, Int> {
        val threads = ConcurrentHashMap.newKeySet<Thread>()
        val running = AtomicInteger()
        val most = AtomicInteger()
        scheduler.begin(stage)
        for (i in 0 until regions) scheduler.enqueue(stage, i * 8, 0, {
            most.accumulateAndGet(running.incrementAndGet(), ::maxOf)
            threads.add(Thread.currentThread())
            inside()
            if (gate != null) {
                gate.countDown()
                check(gate.await(5, TimeUnit.SECONDS)) { "the wave did not get ${gate.count} more participants" }
            }
            val until = System.nanoTime() + nanos
            while (System.nanoTime() < until) Thread.onSpinWait()
            running.decrementAndGet()
        }, null)
        scheduler.run(stage)
        return threads to most.get()
    }

    @Test
    fun spawnParticipantCeilingBoundsOnlySpawningWaves() {
        WorkerPool(5).use { pool ->
            // A zero participant cost always estimates every worker, so only the ceiling can lower it.
            val scheduler = TickScheduler(pool, 1, participantCostNanos = 0.0, spawnParticipants = 2)
            // Cheap regions (dataflow), then heavy ones (claiming once measured): two overlap, never a third.
            repeat(3) {
                val (threads, most) = regionWave(scheduler, Stage.SPAWNING, 8, CountDownLatch(2), nanos = 150_000)
                assertEquals(2, threads.size)
                assertEquals(2, most)
            }
            assertEquals(6, regionWave(scheduler, Stage.CHUNK, 6, CountDownLatch(6)).first.size)
            assertEquals(6, regionWave(scheduler, Stage.BLOCK_ENTITY, 6, CountDownLatch(6)).first.size)
        }
    }

    /** A ceiling of 1 is the attempt-only serial arm: regions run in plan order on the caller, which may then block. */
    @Test
    fun spawnParticipantCeilingOfOneRunsInlineWithoutDeferral() {
        WorkerPool(4).use { pool ->
            val scheduler = TickScheduler(pool, 1, participantCostNanos = 0.0, spawnParticipants = 1)
            val inParallelWave = AtomicInteger()
            val (threads, most) = regionWave(scheduler, Stage.SPAWNING, 6, null) {
                if (WorkerPool.isParallelWaveCaller() || WorkerPool.isWorkerThread()) inParallelWave.incrementAndGet()
            }
            assertEquals(setOf(Thread.currentThread()), threads)
            assertEquals(1, most)
            assertEquals(0, inParallelWave.get(), "inline spawn tasks run as on the server thread: nothing defers")
            assertEquals(5, regionWave(scheduler, Stage.CHUNK, 5, CountDownLatch(5)).first.size)
        }
    }

    @Test
    fun defaultSchedulerHasNoSpawnCeiling() {
        WorkerPool(3).use { pool ->
            val scheduler = TickScheduler(pool, 1)
            assertNull(scheduler.spawnParticipants)
            assertEquals("auto", scheduler.spawnParticipantsLabel)
            assertEquals("2", TickScheduler(pool, 1, spawnParticipants = 2).spawnParticipantsLabel)
            assertFailsWith<IllegalArgumentException> { TickScheduler(pool, 1, spawnParticipants = 0) }
            assertEquals(4, regionWave(TickScheduler(pool, 1, participantCostNanos = 0.0), Stage.SPAWNING, 4, CountDownLatch(4)).first.size)
        }
    }

    @Test
    fun wavesFinishOtherRegionsAndPropagateFailure() {
        val pool = WorkerPool(4)
        val scheduler = TickScheduler(pool, 1)
        val completed = AtomicInteger()
        val boom = IllegalStateException("boom")
        scheduler.begin(Stage.CHUNK)
        for (x in 0 until 6) for (z in 0 until 6) {
            val fail = x == 2 && z == 3
            scheduler.enqueue(Stage.CHUNK, x, z, {
                if (fail) throw boom
                completed.incrementAndGet()
            }, null)
        }
        val thrown = assertFailsWith<RuntimeException> { scheduler.run(Stage.CHUNK) }
        assertSame(boom, thrown.cause)
        assertEquals(35, completed.get())
        // The stage resets even after a failure.
        var runs = 0
        scheduler.begin(Stage.CHUNK)
        scheduler.enqueue(Stage.CHUNK, 0, 0, { runs++ }, null)
        scheduler.run(Stage.CHUNK)
        assertEquals(1, runs)
        pool.close()
    }

    @Test
    fun conflictBoundRegionWavesCapParticipantsToClusterConcurrency() {
        WorkerPool(7).use { pool ->
            val scheduler = TickScheduler(pool, 2, participantCostNanos = 0.0)
            // Single 3x3 cluster at isolation = 2: all regions conflict, so the wave stays on the caller thread.
            val singleThreads = ConcurrentHashMap.newKeySet<Thread>()
            scheduler.begin(Stage.BLOCK_ENTITY)
            for (x in 0..2) for (z in 0..2) repeat(4) {
                scheduler.enqueue(Stage.BLOCK_ENTITY, x, z, { singleThreads.add(Thread.currentThread()) }, null)
            }
            scheduler.run(Stage.BLOCK_ENTITY)
            assertEquals(setOf(Thread.currentThread()), singleThreads, "single-clique wave should not wake workers")

            // Two isolated 3x3 clusters at isolation = 2: at most 2 participants can run concurrently.
            val twoThreads = ConcurrentHashMap.newKeySet<Thread>()
            val gate = CountDownLatch(2)
            scheduler.begin(Stage.SCHEDULED_TICK)
            for (baseX in intArrayOf(0, 20)) for (dx in 0..2) for (dz in 0..2) repeat(4) {
                scheduler.enqueue(Stage.SCHEDULED_TICK, baseX + dx, dz, {
                    twoThreads.add(Thread.currentThread())
                    gate.countDown()
                    gate.await(5, TimeUnit.SECONDS)
                }, null)
            }
            scheduler.run(Stage.SCHEDULED_TICK)
            assertEquals(2, twoThreads.size, "two isolated cliques should involve only 2 threads, not all 8")
        }
    }

    @Test
    fun multiDimensionRegionWaveRunsDimensionsConcurrentlyWhileKeepingPerDimensionIsolation() {
        WorkerPool(4).use { pool ->
            val scheduler = TickScheduler(pool, 2, participantCostNanos = 0.0)
            val dims = listOf("minecraft:overworld", "minecraft:the_nether")
            val bothRunning = CyclicBarrier(2)
            val activeInDim = Array(2) { AtomicInteger() }
            val intraDimOverlap = AtomicInteger()
            val executed = AtomicInteger()

            // Identical chunk coordinates (0,0) in two different dimensions must run concurrently,
            // while adjacent chunks (0,0) and (1,0) within the same dimension must never overlap.
            for (d in dims.indices) {
                scheduler.setActiveDimension(dims[d])
                scheduler.begin(Stage.BLOCK_ENTITY)
                scheduler.enqueue(Stage.BLOCK_ENTITY, 0, 0, {
                    if (activeInDim[d].getAndIncrement() > 0) intraDimOverlap.incrementAndGet()
                    try {
                        bothRunning.await(5, TimeUnit.SECONDS)
                        executed.incrementAndGet()
                    } finally {
                        activeInDim[d].decrementAndGet()
                    }
                }, null)
                scheduler.enqueue(Stage.BLOCK_ENTITY, 1, 0, {
                    if (activeInDim[d].getAndIncrement() > 0) intraDimOverlap.incrementAndGet()
                    try {
                        Thread.onSpinWait()
                        executed.incrementAndGet()
                    } finally {
                        activeInDim[d].decrementAndGet()
                    }
                }, null)
            }

            scheduler.runMulti(Stage.BLOCK_ENTITY, dims)
            assertEquals(4, executed.get(), "every task across both dimensions must run")
            assertEquals(0, intraDimOverlap.get(), "conflicting chunks within one dimension overlapped")
        }
    }
}
