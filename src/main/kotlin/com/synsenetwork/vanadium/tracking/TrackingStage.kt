package com.synsenetwork.vanadium.tracking

import com.synsenetwork.vanadium.Vanadium
import com.synsenetwork.vanadium.tick.Stage
import com.synsenetwork.vanadium.tick.TickScheduler
import net.minecraft.server.MinecraftServer

/**
 * Entity tracking for every level at once, as the last thing a tick does before its packets go out: after entities,
 * block entities, player ticks and chunk sending. Vanilla tracks each level before that level's entities tick, so its
 * players get every movement a tick later. One per server, on its thread.
 */
class TrackingStage(private val server: MinecraftServer, private val scheduler: TickScheduler) {
    private val entityJobs = ArrayList<Runnable>()
    private val playerJobs = ArrayList<Runnable>()

    fun run() {
        val trackers = server.allLevels.map { (it.chunkSource.chunkMap as EntityTrackerAccess).`vanadium$tracker`() }
        try {
            for (tracker in trackers) tracker.prepare(entityJobs, playerJobs)
            runWave(Stage.TRACKING, entityJobs)
            runWave(Stage.OUTPUT, playerJobs)
        } finally {
            entityJobs.clear()
            playerJobs.clear()
        }
        for (tracker in trackers) tracker.finish()
    }

    private fun runWave(stage: Stage, jobs: List<Runnable>) {
        if (!Vanadium.config().enabled || !Vanadium.config().parallelTracking) {
            for (job in jobs) job.run()
            return
        }
        scheduler.runFlat(stage, jobs)
    }
}
