package com.synsenetwork.vanadium.stage

import com.synsenetwork.vanadium.Vanadium
import com.synsenetwork.vanadium.config.VanadiumConfig
import com.synsenetwork.vanadium.diagnostics.WaveDiagnostics
import com.synsenetwork.vanadium.tick.Attempt
import com.synsenetwork.vanadium.tick.TickScheduler
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.function.Consumer
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.block.entity.BeaconBlockEntity
import net.minecraft.world.level.block.entity.BlockEntity
import net.minecraft.world.level.block.entity.ConduitBlockEntity
import net.minecraft.world.level.block.entity.DaylightDetectorBlockEntity
import net.minecraft.world.level.block.entity.PotentSulfurBlockEntity
import net.minecraft.world.level.block.entity.TickingBlockEntity
import net.minecraft.world.level.block.entity.TrialSpawnerBlockEntity
import net.minecraft.world.level.block.entity.vault.VaultBlockEntity
import net.minecraft.world.level.block.piston.PistonMovingBlockEntity
import net.minecraft.world.level.chunk.LevelChunk

/**
 * One server level's part of the BLOCK_ENTITY stage: what `Level.tickBlockEntities` queues for the wave of all levels
 * ([Frame.blockEntities]), created with the level. [tickers] is the level's active ticker list, which only the server
 * thread changes, at [begin].
 *
 * A ticker runs in the wave only when parallel block entities are on, it ticks a block entity directly (not a
 * removed or rebound wrapper), and no serial type rule names it. Every other ticker ticks inline on the server thread, in
 * list order, as in vanilla. Neither ticks before the chunks around it are loaded ([ready]).
 */
class BlockEntityStage(
    private val level: ServerLevel,
    private val tickers: MutableList<TickingBlockEntity>,
    private val frame: Frame,
    private val scheduler: TickScheduler,
) {
    /** Registrations from any thread, also during a wave; they join [tickers] at the next [begin]. */
    private val pending = ConcurrentLinkedQueue<TickingBlockEntity>()
    private var lastChunk = 0L
    private var lastReady = false
    private var cached = false

    /** Replaces `addBlockEntityTicker`. */
    fun add(ticker: TickingBlockEntity) {
        pending.add(ticker)
    }

    /** `tickBlockEntities` HEAD: adds the pending tickers, as vanilla does with its own. */
    fun begin() {
        while (true) {
            val ticker = pending.poll() ?: break
            tickers.add(ticker)
        }
        cached = false
    }

    /** Replaces `tickBlockEntities`' `TickingBlockEntity.tick()`: queues [ticker] for the wave or ticks it here. */
    fun tick(ticker: TickingBlockEntity) {
        val config = Vanadium.config()
        if (!config.enabled) {
            ticker.tick()
            return
        }
        val pos = ticker.pos
        val chunkX = pos.x shr 4
        val chunkZ = pos.z shr 4
        if (!ready(ChunkPos.pack(chunkX, chunkZ))) return
        val turns = frame.blockEntityTurns
        if (!turns.next()) {
            if (canWait(ticker)) return
            turns.added()
        }
        val direct = (ticker as? LevelChunk.RebindableTickingBlockEntityWrapper)?.ticker
        if (!config.parallelBlockEntities || direct !is LevelChunk.BoundTickingBlockEntity<*>) {
            Attempt.tick(TICK, ticker)
            return
        }
        val task = ticker as BlockEntityTaskAccess
        if (config.hasSerialBlockEntityRules() && isSerial(config, task, direct.blockEntity)) {
            Attempt.tick(TICK, ticker)
            return
        }
        if (scheduler.hasDetailedDiagnostics()) {
            val label = BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(direct.blockEntity.type).toString()
            frame.blockEntities.enqueue(chunkX, chunkZ, WaveDiagnostics.NamedTask(label, task))
        } else {
            frame.blockEntities.enqueue(chunkX, chunkZ, task)
        }
    }

    /** Whether a rule names the type of [blockEntity]; [task] keeps the answer until the rules change. */
    private fun isSerial(config: VanadiumConfig, task: BlockEntityTaskAccess, blockEntity: BlockEntity): Boolean {
        val rulesKey = config.serialBlockEntityRulesKey()
        if (task.`vanadium$serialRulesKey`() === rulesKey) return task.`vanadium$isSerial`()
        // No rule can name an unregistered type.
        val id = BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(blockEntity.type)
        val matched = id != null && config.isSerialBlockEntity(id)
        task.`vanadium$setSerial`(rulesKey, matched)
        return matched
    }

    /**
     * Whether [ticker] may miss a tick. Not if it moves blocks, which the blocks around it react to at their own time. Nor if
     * it acts only when the game time is a multiple of some number: those might be the very ticks it always misses.
     */
    private fun canWait(ticker: TickingBlockEntity): Boolean {
        val direct = (ticker as? LevelChunk.RebindableTickingBlockEntityWrapper)?.ticker
        if (direct !is LevelChunk.BoundTickingBlockEntity<*>) return true
        return when (direct.blockEntity) {
            is PistonMovingBlockEntity, is BeaconBlockEntity, is ConduitBlockEntity, is DaylightDetectorBlockEntity,
            is TrialSpawnerBlockEntity, is VaultBlockEntity, is PotentSulfurBlockEntity,
            -> false
            else -> true
        }
    }

    /**
     * Whether the block entities of packed chunk [chunkKey] may tick: once all the chunks around it are FULL, like its scheduled
     * ticks. Vanilla ticks them earlier, and one that reads past the chunk's edge waits for the neighbour:
     * `BlockEntity.setChanged` alone (furnaces, hoppers, vaults, …) looks for comparators up to two blocks away.
     *
     * The answer for the last chunk asked about is kept until the next [begin]: tickers are registered chunk by
     * chunk, so consecutive block entities mostly share a chunk.
     */
    internal fun ready(chunkKey: Long): Boolean {
        if (cached && chunkKey == lastChunk) return lastReady
        val ready = level.chunkSource.isPositionTicking(chunkKey)
        lastChunk = chunkKey
        lastReady = ready
        cached = true
        return ready
    }

    companion object {
        /** Kept as an object: a reference made per tick would allocate. */
        @JvmField
        val TICK: Consumer<TickingBlockEntity> = Consumer(TickingBlockEntity::tick)
    }
}
