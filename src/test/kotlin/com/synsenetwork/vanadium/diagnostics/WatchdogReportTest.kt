package com.synsenetwork.vanadium.diagnostics

import com.synsenetwork.vanadium.concurrent.Interactions
import com.synsenetwork.vanadium.tick.RegionGrid
import com.synsenetwork.vanadium.tick.Stage
import com.synsenetwork.vanadium.tick.TickScheduler
import com.synsenetwork.vanadium.tick.WorkerPool
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class WatchdogReportTest {
    @Test
    fun watchedRegionWaveNamesStageRegionAndBusyAndIdleWorkers() {
        val entered = CountDownLatch(2)
        val release = CountDownLatch(1)
        val pool = WorkerPool(2)
        val caller = Executors.newSingleThreadExecutor { Thread(it, "watchdog-caller") }
        try {
            WaveDiagnostics({}, System::nanoTime).use { diagnostics ->
                diagnostics.setThreshold(60_000)
                diagnostics.isDetailed = true
                val scheduler = TickScheduler(pool, Interactions(pool), 2, null)
                scheduler.setDiagnostics(diagnostics)
                val grid = RegionGrid(Stage.BLOCK_ENTITY)
                grid.selectWorld("test:hung")
                scheduler.begin(grid)
                val blocked = Runnable {
                    entered.countDown()
                    if (!release.await(5, TimeUnit.SECONDS)) throw AssertionError("fixture timeout")
                }
                // Far enough apart to be separate, non-conflicting regions: the caller and one worker run them.
                for (chunkX in intArrayOf(0, 64)) grid.enqueue(chunkX, 0, WaveDiagnostics.NamedTask("example:machine", blocked))
                val wave = caller.submit { scheduler.run(grid) }
                assertTrue(entered.await(5, TimeUnit.SECONDS))

                val details = WatchdogReport.details(scheduler, Thread.getAllStackTraces())
                assertEquals("2 workers + server thread, isolation 2 chunks", details["Scheduler"])
                val summary = details.getValue("Wave")
                assertTrue("stage=BLOCK_ENTITY isolation=2" in summary, summary)
                assertTrue("2 participants" in details.getValue("Latest parallel wave"), details.toString())
                val busy = details.getValue("Busy workers")
                for (expected in listOf("Vanadium-Worker-1 [", "region=test:hung chunks (", "task=example:machine", javaClass.name)) {
                    assertTrue(expected in busy, busy)
                }
                assertTrue("Vanadium-Worker-2" in details.getValue("Idle workers"), details.toString())

                release.countDown()
                wave.get(5, TimeUnit.SECONDS)
            }
        } finally {
            release.countDown()
            caller.shutdownNow()
            assertTrue(caller.awaitTermination(5, TimeUnit.SECONDS))
            pool.close()
        }
    }

    @Test
    fun unwatchedWaveReportsStageProgressAndStacks() {
        val entered = CountDownLatch(2)
        val release = CountDownLatch(1)
        val pool = WorkerPool(1)
        val caller = Executors.newSingleThreadExecutor { Thread(it, "watchdog-caller") }
        try {
            val scheduler = TickScheduler(pool, Interactions(pool), 2, null)
            val before = WatchdogReport.details(scheduler, Thread.getAllStackTraces())
            assertEquals("no stage begun yet", before["Wave"])
            scheduler.begin(RegionGrid(Stage.CHUNK))
            val blocked = Runnable {
                entered.countDown()
                if (!release.await(5, TimeUnit.SECONDS)) throw AssertionError("fixture timeout")
            }
            // The caller and the worker each claim one task and block in it; the third stays unclaimed.
            val wave = caller.submit { pool.runWave(listOf(blocked, blocked, blocked)) }
            assertTrue(entered.await(5, TimeUnit.SECONDS))

            val details = WatchdogReport.details(scheduler, Thread.getAllStackTraces())
            assertTrue(details.getValue("Wave").startsWith("stage=CHUNK (the stage last begun"), details.toString())
            assertTrue(details.getValue("Latest parallel wave").startsWith("0 of 3 tasks finished, 1 unclaimed, 2 participants"), details.toString())
            val busy = details.getValue("Busy workers")
            assertTrue("Vanadium-Worker-1 [" in busy && javaClass.name in busy, busy)

            release.countDown()
            wave.get(5, TimeUnit.SECONDS)
            val finished = WatchdogReport.details(scheduler, Thread.getAllStackTraces())
            assertTrue(finished.getValue("Latest parallel wave").startsWith("3 of 3 tasks finished, 0 unclaimed"), finished.toString())
        } finally {
            release.countDown()
            caller.shutdownNow()
            assertTrue(caller.awaitTermination(5, TimeUnit.SECONDS))
            pool.close()
        }
    }
}
