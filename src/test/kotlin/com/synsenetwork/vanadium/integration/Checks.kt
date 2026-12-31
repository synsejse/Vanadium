package com.synsenetwork.vanadium.integration

import com.synsenetwork.vanadium.Vanadium
import java.util.concurrent.TimeUnit
import net.minecraft.core.BlockPos
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.entity.Entity
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.entity.EntitySectionStorage
import net.minecraft.world.level.entity.PersistentEntitySectionManager

/** Live checks fail the server start with a plain assertion message. */
internal fun check(ok: Boolean, message: () -> String) {
    if (!ok) throw AssertionError(message())
}

internal fun check(ok: Boolean, message: String) = check(ok) { message }

/** Runs [block] once the chunk at [pos] ticks entities, and keeps it loaded until then. */
internal fun withTickingChunk(level: ServerLevel, pos: BlockPos, block: () -> Unit) {
    val chunk = ChunkPos.containing(pos)
    level.setChunkForced(chunk.x(), chunk.z(), true)
    try {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        level.chunkSource.mainThreadProcessor.managedBlock { System.nanoTime() >= deadline || level.isPositionEntityTicking(pos) }
        check(level.isPositionEntityTicking(pos)) { "chunk $chunk did not load" }
        block()
    } finally {
        level.setChunkForced(chunk.x(), chunk.z(), false)
    }
}

@Suppress("UNCHECKED_CAST")
internal fun sectionStorage(level: ServerLevel): EntitySectionStorage<Entity> {
    val manager = ServerLevel::class.java.getDeclaredField("entityManager").apply { isAccessible = true }.get(level)
    return PersistentEntitySectionManager::class.java.getDeclaredField("sectionStorage").apply { isAccessible = true }
        .get(manager) as EntitySectionStorage<Entity>
}

/**
 * [block] with `fastPaths` off, so the calls in it run vanilla's own methods: the reference a fast path's result is
 * compared with. Only on the server thread between waves, where nothing else reads the option.
 */
internal inline fun <T> withVanillaPaths(block: () -> T): T {
    val config = Vanadium.config()
    check(config.fastPaths, "fastPaths is already off")
    config.fastPaths = false
    try {
        return block()
    } finally {
        config.fastPaths = true
    }
}
