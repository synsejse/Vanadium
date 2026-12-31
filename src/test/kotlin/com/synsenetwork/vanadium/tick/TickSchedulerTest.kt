package com.synsenetwork.vanadium.tick

import com.synsenetwork.vanadium.concurrent.Interactions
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
    private fun scheduler(pool: WorkerPool, isolation: Int, participantCostNanos: Double, criticalPathShare: Double = 0.8,
                          spawnParticipants: Int? = null) =
        TickScheduler(pool, Interactions(pool), isolation, participantCostNanos, criticalPathShare, spawnParticipants)

    @Test
    fun runsEveryEnqueuedTaskExactlyOnce() {
        val pool = WorkerPool(4)
        val scheduler = TickScheduler(pool, Interactions(pool), 8, null)
        val grid = RegionGrid(Stage.CHUNK)
        val counts = ConcurrentHashMap<String, Int>()
        scheduler.begin(grid)
        for (x in 0 until 16) for (z in 0 until 16) {
            grid.enqueue(x, z, { counts.merge("$x,$z", 1, Int::plus) })
        }
        scheduler.run(grid)
        assertEquals(256, counts.size)
        assertTrue(counts.values.all { it == 1 })
        pool.close()
    }

    @Test
    fun runClearsStageSoNextTickStartsFresh() {
        val pool = WorkerPool(2)
        val scheduler = TickScheduler(pool, Interactions(pool), 8, null)
        val grid = RegionGrid(Stage.CHUNK)
        var runs = 0
        scheduler.begin(grid)
        grid.enqueue(0, 0, { runs++ })
        scheduler.run(grid)
        scheduler.run(grid) // nothing queued this time
        assertEquals(1, runs)
        pool.close()
    }

    @Test
    fun wavesNeverRunChunksWithinIsolationTogether() {
        val pool = WorkerPool(8)
        val scheduler = TickScheduler(pool, Interactions(pool), 1, null)
        val grid = RegionGrid(Stage.BLOCK_ENTITY)
        val size = 12
        val running = Array(size) { Array(size) { AtomicInteger() } }
        val violations = AtomicInteger()
        val executed = AtomicInteger()
        fun tasksAt(x: Int, z: Int, round: Int) = 1 + (x * 7 + z * 3 + round) % 4
        repeat(40) { round ->
            scheduler.begin(grid)
            for (x in 0 until size) for (z in 0 until size) repeat(tasksAt(x, z, round)) {
                grid.enqueue(x, z, {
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
                })
            }
            scheduler.run(grid)
        }
        val expected = (0 until 40).sumOf { round -> (0 until size).sumOf { x -> (0 until size).sumOf { z -> tasksAt(x, z, round) } } }
        assertEquals(expected, executed.get())
        assertEquals(0, violations.get(), "chunks within isolation overlapped")
        pool.close()
    }

    @Test
    fun heavyRegionsSwitchToClaimingAndKeepIsolation() {
        val pool = WorkerPool(6)
        val scheduler = TickScheduler(pool, Interactions(pool), 1, null)
        val grid = RegionGrid(Stage.BLOCK_ENTITY)
        val size = 6
        val running = Array(size) { Array(size) { AtomicInteger() } }
        val violations = AtomicInteger()
        val executed = AtomicInteger()
        repeat(6) {
            scheduler.begin(grid)
            for (x in 0 until size) for (z in 0 until size) {
                grid.enqueue(x, z, {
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
                })
            }
            scheduler.run(grid)
        }
        assertEquals(6 * size * size, executed.get())
        assertEquals(0, violations.get(), "chunks within isolation overlapped")
        pool.close()
    }

    @Test
    fun wavesKeepEnqueueOrderWithinChunks() {
        val pool = WorkerPool(4)
        val scheduler = TickScheduler(pool, Interactions(pool), 2, null)
        val grid = RegionGrid(Stage.CHUNK)
        val seen = List(9) { Collections.synchronizedList(ArrayList<Int>()) }
        scheduler.begin(grid)
        for (i in 0 until 50) for (c in 0 until 9) {
            grid.enqueue((c % 3) * 2, (c / 3) * 2, { seen[c].add(i) })
        }
        scheduler.run(grid)
        for (values in seen) assertEquals((0 until 50).toList(), values)
        pool.close()
    }

    @Test
    fun participantsFollowEstimatedWork() {
        WorkerPool(15).use { pool ->
            val scheduler = scheduler(pool, 1, 2_000.0)
            assertEquals(16, scheduler.participants(1000, 0.0), "unknown cost must use every worker")
            assertEquals(3, scheduler.participants(3, 0.0))
            assertEquals(1, scheduler.participants(1000, 1_000.0), "a wave cheaper than one thread's cost runs inline")
            assertEquals(10, scheduler.participants(1000, 200_000.0))
            assertEquals(4, scheduler.participants(4, 200_000.0), "never more participants than tasks")
            assertEquals(16, scheduler.participants(1000, 1e9), "never more participants than threads")
            assertEquals(16, scheduler(pool, 1, 0.0).participants(1000, 1_000.0))
            // Every slice grows with the wave: twice the participants for four times the work.
            assertEquals(2 * scheduler.participants(1000, 50_000.0), scheduler.participants(1000, 200_000.0))
        }
    }

    @Test
    fun flatWavesGetNoMoreThreadsThanFinishWhileTheLongestTaskRuns() {
        WorkerPool(35).use { pool ->
            val scheduler = scheduler(pool, 1, 1.0, criticalPathShare = 0.8)
            assertEquals(36, scheduler.flatParticipants(600, 60e6, 0.0), "unknown longest task: every worker")
            // 60 ms with a 2.5 ms task: the other 57.5 ms over 2 ms slices is 29 threads, plus the one running it.
            assertEquals(30, scheduler.flatParticipants(600, 60e6, 2.5e6))
            // Short tasks (a balanced wave) bound nothing.
            assertEquals(36, scheduler.flatParticipants(4096, 60e6, 50_000.0))
            // A task nearly as long as the whole wave: one more thread runs what is left; the whole wave, none.
            assertEquals(2, scheduler.flatParticipants(600, 60e6, 50e6))
            assertEquals(1, scheduler.flatParticipants(600, 60e6, 60e6))
            // The work estimate still bounds first.
            assertEquals(1, scheduler(pool, 1, 1e9).flatParticipants(600, 60e6, 2.5e6))
            assertEquals(36, scheduler(pool, 1, 1.0, criticalPathShare = 0.0)
                .flatParticipants(600, 60e6, 2.5e6), "a share of 0 never bounds")
        }
    }

    @Test
    fun cheapMeasuredWavesRunOnTheCaller() {
        WorkerPool(4).use { pool ->
            // Involving a thread "costs" a second, so any measured wave runs inline; the first is unmeasured.
            val scheduler = scheduler(pool, 1, 1e9)
            val grid = RegionGrid(Stage.BLOCK_ENTITY)
            fun regionWave(gate: CountDownLatch?): Set<Thread> {
                val threads = ConcurrentHashMap.newKeySet<Thread>()
                scheduler.begin(grid)
                for (i in 0 until 5) grid.enqueue(i * 4, 0, {
                    threads.add(Thread.currentThread())
                    if (gate != null) {
                        gate.countDown()
                        check(gate.await(5, TimeUnit.SECONDS)) { "the unmeasured wave did not use every worker" }
                    }
                })
                scheduler.run(grid)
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
            val scheduler = scheduler(pool, 1, 1.0)
            val grid = RegionGrid(Stage.BLOCK_ENTITY)
            repeat(3) {
                val gate = CountDownLatch(4)
                val threads = ConcurrentHashMap.newKeySet<Thread>()
                scheduler.begin(grid)
                for (i in 0 until 4) grid.enqueue(i * 4, 0, {
                    threads.add(Thread.currentThread())
                    gate.countDown()
                    check(gate.await(5, TimeUnit.SECONDS)) { "a measured wave dropped a worker" }
                    Thread.sleep(1)
                })
                scheduler.run(grid)
                assertEquals(4, threads.size)
            }
        }
    }

    /** Runs [regions] separate tasks in [grid] and returns the threads they ran on and the most that overlapped. */
    private fun regionWave(scheduler: TickScheduler, grid: RegionGrid, regions: Int, gate: CountDownLatch?,
                           nanos: Long = 0, inside: () -> Unit = {}): Pair<Set<Thread>, Int> {
        val threads = ConcurrentHashMap.newKeySet<Thread>()
        val running = AtomicInteger()
        val most = AtomicInteger()
        scheduler.begin(grid)
        for (i in 0 until regions) grid.enqueue(i * 8, 0, {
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
        })
        scheduler.run(grid)
        return threads to most.get()
    }

    @Test
    fun spawnParticipantCeilingBoundsOnlySpawningWaves() {
        WorkerPool(5).use { pool ->
            // A zero participant cost always estimates every worker, so only the ceiling can lower it.
            val scheduler = scheduler(pool, 1, 0.0, spawnParticipants = 2)
            // Cheap regions (dataflow), then heavy ones (claiming once measured): two overlap, never a third.
            val spawning = RegionGrid(Stage.SPAWNING)
            repeat(3) {
                val (threads, most) = regionWave(scheduler, spawning, 8, CountDownLatch(2), nanos = 150_000)
                assertEquals(2, threads.size)
                assertEquals(2, most)
            }
            assertEquals(6, regionWave(scheduler, RegionGrid(Stage.CHUNK), 6, CountDownLatch(6)).first.size)
            assertEquals(6, regionWave(scheduler, RegionGrid(Stage.BLOCK_ENTITY), 6, CountDownLatch(6)).first.size)
        }
    }

    /** A ceiling of 1 is the attempt-only serial arm: regions run in plan order on the caller, which may then block. */
    @Test
    fun spawnParticipantCeilingOfOneRunsInlineWithoutDeferral() {
        WorkerPool(4).use { pool ->
            val scheduler = scheduler(pool, 1, 0.0, spawnParticipants = 1)
            val inParallelWave = AtomicInteger()
            val (threads, most) = regionWave(scheduler, RegionGrid(Stage.SPAWNING), 6, null) {
                if (CurrentWave.isParallelWaveCaller() || CurrentWave.isWorkerThread()) inParallelWave.incrementAndGet()
            }
            assertEquals(setOf(Thread.currentThread()), threads)
            assertEquals(1, most)
            assertEquals(0, inParallelWave.get(), "inline spawn tasks run as on the server thread: nothing defers")
            assertEquals(5, regionWave(scheduler, RegionGrid(Stage.CHUNK), 5, CountDownLatch(5)).first.size)
        }
    }

    @Test
    fun defaultSchedulerHasNoSpawnCeiling() {
        WorkerPool(3).use { pool ->
            val scheduler = TickScheduler(pool, Interactions(pool), 1, null)
            assertNull(scheduler.spawnParticipants())
            assertEquals("auto", scheduler.spawnParticipantsLabel())
            assertEquals("2", TickScheduler(pool, Interactions(pool), 1, 2).spawnParticipantsLabel())
            assertFailsWith<IllegalArgumentException> { TickScheduler(pool, Interactions(pool), 1, 0) }
            assertEquals(4, regionWave(scheduler(pool, 1, 0.0), RegionGrid(Stage.SPAWNING), 4, CountDownLatch(4)).first.size)
        }
    }

    @Test
    fun wavesFinishOtherRegionsAndPropagateFailure() {
        val pool = WorkerPool(4)
        val scheduler = TickScheduler(pool, Interactions(pool), 1, null)
        val grid = RegionGrid(Stage.CHUNK)
        val completed = AtomicInteger()
        val boom = IllegalStateException("boom")
        scheduler.begin(grid)
        for (x in 0 until 6) for (z in 0 until 6) {
            val fail = x == 2 && z == 3
            grid.enqueue(x, z, {
                if (fail) throw boom
                completed.incrementAndGet()
            })
        }
        val thrown = assertFailsWith<RuntimeException> { scheduler.run(grid) }
        assertSame(boom, thrown.cause)
        assertEquals(35, completed.get())
        // The stage resets even after a failure.
        var runs = 0
        scheduler.begin(grid)
        grid.enqueue(0, 0, { runs++ })
        scheduler.run(grid)
        assertEquals(1, runs)
        pool.close()
    }

    @Test
    fun conflictBoundRegionWavesCapParticipantsToClusterConcurrency() {
        WorkerPool(7).use { pool ->
            val scheduler = scheduler(pool, 2, 0.0)
            // Single 3x3 cluster at isolation = 2: all regions conflict, so the wave stays on the caller thread.
            val singleThreads = ConcurrentHashMap.newKeySet<Thread>()
            val one = RegionGrid(Stage.BLOCK_ENTITY)
            scheduler.begin(one)
            for (x in 0..2) for (z in 0..2) repeat(4) {
                one.enqueue(x, z) { singleThreads.add(Thread.currentThread()) }
            }
            scheduler.run(one)
            assertEquals(setOf(Thread.currentThread()), singleThreads, "single-clique wave should not wake workers")

            // Two isolated 3x3 clusters at isolation = 2: at most 2 participants can run concurrently.
            val twoThreads = ConcurrentHashMap.newKeySet<Thread>()
            val gate = CountDownLatch(2)
            val two = RegionGrid(Stage.SCHEDULED_TICK)
            scheduler.begin(two)
            for (baseX in intArrayOf(0, 20)) for (dx in 0..2) for (dz in 0..2) repeat(4) {
                two.enqueue(baseX + dx, dz) {
                    twoThreads.add(Thread.currentThread())
                    gate.countDown()
                    gate.await(5, TimeUnit.SECONDS)
                }
            }
            scheduler.run(two)
            assertEquals(2, twoThreads.size, "two isolated cliques should involve only 2 threads, not all 8")
        }
    }

    /** The same chunk of two levels runs at the same time, while neighbours within one level never do. */
    @Test
    fun levelsShareAWaveWithoutConflicting() {
        WorkerPool(4).use { pool ->
            val scheduler = scheduler(pool, 2, 0.0)
            val grid = RegionGrid(Stage.BLOCK_ENTITY)
            val both = CyclicBarrier(2)
            val running = Array(2) { AtomicInteger() }
            val overlaps = AtomicInteger()
            val executed = AtomicInteger()
            repeat(3) {
                scheduler.begin(grid)
                for (level in 0..1) {
                    grid.selectWorld("level$level")
                    for (chunkX in 0..1) grid.enqueue(chunkX, 0) {
                        if (running[level].getAndIncrement() > 0) overlaps.incrementAndGet()
                        try {
                            if (chunkX == 0) both.await(5, TimeUnit.SECONDS)
                            executed.incrementAndGet()
                        } finally {
                            running[level].decrementAndGet()
                        }
                    }
                }
                scheduler.run(grid)
            }
            assertEquals(12, executed.get())
            assertEquals(0, overlaps.get(), "neighbouring chunks of one level overlapped")
        }
    }
}
