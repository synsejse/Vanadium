package com.synsenetwork.vanadium.integration

import com.synsenetwork.vanadium.Vanadium
import com.synsenetwork.vanadium.chunk.ParallelChunkCache
import net.minecraft.server.level.DistanceManager
import net.minecraft.server.level.ServerChunkCache
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.chunk.LevelChunk
import net.minecraft.world.level.chunk.status.ChunkStatus
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal object ChunkLookupChecks {
    fun run(level: ServerLevel) {
        val source = level.chunkSource
        checkLongSimulationDistance(source)
        check(source is ParallelChunkCache, "parallel chunk cache was not installed")
        // Untracked positions distinguish setLoaded publication from vanilla holder lookup.
        val positions = listOf(ChunkPos(-100000, -1), ChunkPos(-1, -100000), ChunkPos(100000, 0))
        val chunks = positions.map { LevelChunk(level, it) }
        val replacement = LevelChunk(level, positions.first())
        val enabled = Vanadium.config().enabled
        val readers = Executors.newFixedThreadPool(4)
        try {
            chunks.forEach { it.setLoaded(true) }
            for (active in listOf(true, false)) {
                Vanadium.config().enabled = active
                val jobs = List(4) {
                    readers.submit {
                        repeat(100) {
                            for (chunk in chunks) {
                                val pos = chunk.pos
                                check(source.getChunkNow(pos.x(), pos.z()) === chunk, "loaded lookup missed")
                                check(source.getChunk(pos.x(), pos.z(), ChunkStatus.FULL, false) === chunk, "FULL lookup missed")
                                check(source.hasChunk(pos.x(), pos.z()), "loaded chunk reported absent")
                            }
                        }
                    }
                }
                jobs.forEach { it.get(10, TimeUnit.SECONDS) }
                // A loaded full chunk satisfies every lower ChunkStatus lock-free (matching vanilla FULL >= status).
                val pos = positions.first()
                check(source.getChunk(pos.x(), pos.z(), ChunkStatus.STRUCTURE_STARTS, false) === chunks.first(),
                    "FULL chunk missed STRUCTURE_STARTS lookup")
                check(source.getChunk(pos.x(), pos.z(), ChunkStatus.STRUCTURE_REFERENCES, false) === chunks.first(),
                    "FULL chunk missed STRUCTURE_REFERENCES lookup")
                check(source.getChunk(pos.x(), pos.z(), ChunkStatus.BIOMES, false) === chunks.first(),
                    "FULL chunk missed BIOMES lookup")
            }
            replacement.setLoaded(true)
            chunks.first().setLoaded(false)
            val pos = positions.first()
            check(source.getChunkNow(pos.x(), pos.z()) === replacement, "old unload removed the replacement")
            replacement.setLoaded(false)
            for (chunk in chunks) chunk.setLoaded(false)
            for (pos in positions) {
                check(source.getChunkNow(pos.x(), pos.z()) == null, "unloaded chunk retained")
                check(!source.hasChunk(pos.x(), pos.z()), "untracked chunk reported present")
                check(source.getChunk(pos.x(), pos.z(), ChunkStatus.FULL, false) == null, "missing lookup returned a chunk")
            }
            // Exercise real misses/loads and publication, with Vanadium still disabled.
            for (index in 0..1) {
                val chunk = level.getChunk(-8 - index, -8)
                check(source.getChunkNow(chunk.pos.x(), chunk.pos.z()) === chunk, "loaded chunk was not published")
            }
            // Vanilla's four-entry cache must remain empty (immutable after <init>) so super.getChunk never races it.
            val lastPos = serverChunkCacheField(source, "lastChunkPos") as LongArray
            val lastStatus = serverChunkCacheField(source, "lastChunkStatus") as Array<*>
            val lastChunk = serverChunkCacheField(source, "lastChunk") as Array<*>
            check(lastPos.all { it == ChunkPos.INVALID_CHUNK_POS }, "four-entry cache recorded a chunk position")
            check(lastStatus.all { it == null }, "four-entry cache recorded a chunk status")
            check(lastChunk.all { it == null }, "four-entry cache retained a chunk")
            println("CHUNK_LOOKUP_CHECKS_PASSED enabled=on/off")
        } finally {
            readers.shutdownNow()
            try {
                check(readers.awaitTermination(10, TimeUnit.SECONDS), "chunk readers did not stop")
            } finally {
                chunks.forEach { it.setLoaded(false) }
                replacement.setLoaded(false)
                Vanadium.config().enabled = enabled
            }
        }
    }

    /** `server.properties` may have any simulation distance; C2ME follows players no further than 32 chunks. */
    private fun checkLongSimulationDistance(source: ServerChunkCache) {
        val tickets = DistanceManager::class.java.getDeclaredField("playerTicketManager").apply { isAccessible = true }
            .get(source.chunkMap.distanceManager)
        val followed = tickets.javaClass.getDeclaredField("viewDistance").apply { isAccessible = true }
        val usual = followed.getInt(tickets)
        source.setSimulationDistance(40)
        check(followed.getInt(tickets) == 32) { "players are followed for ${followed.getInt(tickets)} chunks" }
        source.setSimulationDistance(usual)
        check(followed.getInt(tickets) == usual, "the simulation distance could not be set back")
    }

    private fun serverChunkCacheField(source: net.minecraft.server.level.ServerChunkCache, name: String): Any =
        net.minecraft.server.level.ServerChunkCache::class.java.getDeclaredField(name).apply { isAccessible = true }.get(source)
}
