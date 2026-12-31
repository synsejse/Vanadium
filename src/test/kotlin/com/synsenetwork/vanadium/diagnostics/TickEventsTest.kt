package com.synsenetwork.vanadium.diagnostics

import com.synsenetwork.vanadium.concurrent.Interactions
import com.synsenetwork.vanadium.tick.PreparationKind
import com.synsenetwork.vanadium.tick.RegionGrid
import com.synsenetwork.vanadium.tick.Stage
import com.synsenetwork.vanadium.tick.TickScheduler
import com.synsenetwork.vanadium.tick.WorkerPool
import java.nio.file.Files
import jdk.jfr.Recording
import jdk.jfr.consumer.RecordingFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TickEventsTest {
    @Test
    fun wavesAndPreparationsAreRecordedWithTheirShape() {
        val file = Files.createTempFile("vanadium-events", ".jfr")
        val pool = WorkerPool(2)
        try {
            Recording().use { recording ->
                listOf("vanadium.Wave", "vanadium.Preparation", "vanadium.ServerTick").forEach { recording.enable(it) }
                recording.start()
                val tick = ServerTickEvent()
                tick.begin()
                val scheduler = TickScheduler(pool, Interactions(pool), 2, null)
                val grid = RegionGrid(Stage.BLOCK_ENTITY)
                scheduler.begin(grid)
                for (x in intArrayOf(0, 0, 4, 8)) grid.enqueue(x, 0) {}
                scheduler.run(grid)
                scheduler.prepare(PreparationKind.SPAWN_COUNTS, List(5) { Runnable {} })
                tick.commit()
                recording.stop()
                recording.dump(file)
            }
            val events = RecordingFile.readAllEvents(file).groupBy { it.eventType.name }
            val wave = events.getValue("vanadium.Wave").single()
            assertEquals("BLOCK_ENTITY", wave.getString("stage"))
            assertEquals(3, wave.getInt("regions"))
            assertEquals(4, wave.getInt("tasks"))
            assertEquals(3, wave.getInt("participants")) // Two workers plus the calling thread.
            assertEquals(2, wave.getInt("isolation"))
            val preparation = events.getValue("vanadium.Preparation").single()
            assertEquals("SPAWN_COUNTS", preparation.getString("kind"))
            assertEquals(5, preparation.getInt("jobs"))
            assertTrue(events.getValue("vanadium.ServerTick").single().duration >= wave.duration)
        } finally {
            pool.close()
            Files.deleteIfExists(file)
        }
    }
}
