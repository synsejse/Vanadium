package com.synsenetwork.vanadium.integration

import com.synsenetwork.vanadium.VanadiumServer
import com.mojang.authlib.GameProfile
import com.synsenetwork.vanadium.chunk.ParallelChunkCache
import com.synsenetwork.vanadium.live.TestPlayer
import com.synsenetwork.vanadium.live.runCommand
import com.synsenetwork.vanadium.stage.BlockEntityStage
import com.synsenetwork.vanadium.stage.ChunkTickAccess
import com.synsenetwork.vanadium.stage.ScheduledTickStage
import com.synsenetwork.vanadium.tick.Attempt
import com.synsenetwork.vanadium.tick.Pace
import com.synsenetwork.vanadium.tick.WorkerPool
import it.unimi.dsi.fastutil.longs.LongSet
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.Consumer
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.core.registries.Registries
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ClientInformation
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.server.level.TicketType
import net.minecraft.server.network.ServerGamePacketListenerImpl
import net.minecraft.world.entity.InsideBlockEffectApplier
import net.minecraft.world.entity.boss.enderdragon.EndCrystal
import net.minecraft.world.entity.decoration.ArmorStand
import net.minecraft.world.level.BlockEventData
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.CommandBlock
import net.minecraft.world.level.block.RedstoneWireBlock
import net.minecraft.world.level.block.RedstoneLampBlock
import net.minecraft.world.level.block.TripWireBlock
import net.minecraft.world.level.block.TripWireHookBlock
import net.minecraft.world.level.block.entity.CommandBlockEntity
import net.minecraft.world.level.block.entity.TickingBlockEntity
import net.minecraft.world.level.chunk.LevelChunk
import net.minecraft.world.level.chunk.status.ChunkStatus
import net.minecraft.world.level.levelgen.structure.BuiltinStructures
import net.minecraft.world.phys.Vec3
import net.minecraft.world.ticks.LevelChunkTicks
import net.minecraft.world.ticks.LevelTicks
import net.minecraft.world.ticks.ScheduledTick

/**
 * What needs a chunk that is not loaded ends there and starts over once it has come, on a worker as on the server thread:
 * nobody waits for it ([Attempt]).
 */
internal class MissingChunkChecks private constructor(private val level: ServerLevel) {
    private val chunks = level.chunkSource as? ParallelChunkCache ?: error("parallel chunk cache was not installed")

    private fun run() {
        WorkerPool(1).use { pool ->
            checkLookups(pool)
            checkStructures(pool)
            checkSpawning(pool)
        }
        checkScheduledTick()
        checkBlockEvent()
        checkBlockEntities()
        checkCommand()
        println("MISSING_CHUNK_CHECKS_PASSED")
    }

    /** One chunk that nobody loads, and one that is on its way but which only the server thread can finish. */
    private fun checkLookups(pool: WorkerPool) {
        val scheduled = untracked(3001, -3001)
        val unknown = untracked(3100, -3001)
        chunks.addTicketAndLoadWithRadius(TicketType.PLAYER_LOADING, scheduled, 0)
        check(chunks.hasChunk(scheduled.x(), scheduled.z())) { "chunk $scheduled is not on its way" }
        Attempt.inFrame { check(!chunks.hasChunk(scheduled.x(), scheduled.z())) { "a level's tick would wait for chunk $scheduled" } }
        val ended = AtomicInteger()
        for (pos in listOf(scheduled, unknown)) {
            inWave(pool) {
                check(!chunks.hasChunk(pos.x(), pos.z())) { "chunk $pos counts as loaded" }
                check(chunks.getChunk(pos.x(), pos.z(), ChunkStatus.FULL, false) == null) { "chunk $pos was found" }
                if (!attempt { chunks.getChunk(pos.x(), pos.z(), ChunkStatus.FULL, true) }) ended.incrementAndGet()
                val failure = runCatching { chunks.getChunk(pos.x(), pos.z(), ChunkStatus.FULL, true) }.exceptionOrNull()
                check(failure is IllegalStateException) { "what is no attempt got $failure for chunk $pos" }
            }
            awaitChunk(pos, ChunkStatus.FULL)
            inWave(pool) {
                check(attempt { check(chunks.getChunk(pos.x(), pos.z(), ChunkStatus.FULL, true) === chunks.getChunkNow(pos.x(), pos.z())) }) {
                    "chunk $pos is still missing"
                }
            }
            check(!level.shouldTickBlocksAt(pos.pack())) { "machines run in chunk $pos, which was only looked at" }
        }
        check(ended.get() == 4) { "${ended.get()} of 4 attempts ended" }
        chunks.removeTicketWithRadius(TicketType.PLAYER_LOADING, scheduled, 0)
    }

    /** The predicate of an advancement asks for a structure whose start is not loaded. */
    private fun checkStructures(pool: WorkerPool) {
        val start = untracked(40_100, 40_100)
        inWave(pool) {
            check(attempt { level.structureManager().fillStartsForStructure(mineshaft(), LongSet.of(start.pack())) { error("found $it") } }) {
                "a search for a structure ended"
            }
        }
        awaitChunk(start, ChunkStatus.STRUCTURE_STARTS)
    }

    /** What spawns in a chunk depends on the structures that reach into it: nothing does until their starts are there. */
    private fun checkSpawning(pool: WorkerPool) {
        val start = untracked(40_000, 40_000)
        val chunk = LevelChunk(level, ChunkPos(-100_000, 7))
        chunk.addReferenceForStructure(mineshaft(), start.pack())
        val stage = (level.chunkSource as ChunkTickAccess).`vanadium$chunkStage`()
        val spawned = AtomicInteger()
        val spawn = Runnable { spawned.incrementAndGet() }
        pool.runWave(listOf(stage.SpawnTask(chunk, spawn), stage.SpawnTask(chunk, spawn)))
        check(spawned.get() == 0) { "${spawned.get()} spawns ran with a structure start missing" }
        stage.loadMissingStarts()
        awaitChunk(start, ChunkStatus.STRUCTURE_STARTS)
        pool.runWave(listOf(stage.SpawnTask(chunk, spawn), stage.SpawnTask(chunk, spawn)))
        check(spawned.get() == 2) { "${spawned.get()} of 2 spawns ran once the structure start was there" }
    }

    private fun mineshaft() = checkNotNull(level.registryAccess().lookupOrThrow(Registries.STRUCTURE).getValue(BuiltinStructures.MINESHAFT))

    /** The tick of a block that ends early is due again in the next game tick. */
    private fun checkScheduledTick() {
        val missing = untracked(3200, -3001)
        val pos = BlockPos(0, 100, 0)
        val ticks = LevelTicks<String> { true }
        ticks.addContainer(ChunkPos(0, 0), LevelChunkTicks())
        ticks.schedule(ScheduledTick("test", pos, 0, 0))
        val stage = ScheduledTickStage(VanadiumServer.instance()!!.scheduler())
        var begun = 0
        var finished = 0
        fun run(time: Long) = stage.runDue(listOf(ScheduledTickStage.Source(level, ticks, time) { _, _ ->
            begun++
            level.getBlockState(missing.worldPosition)
            finished++
        }), Pace(least = 1), Long.MAX_VALUE)
        run(0)
        check(begun == 1 && finished == 0 && ticks.hasScheduledTick(pos, "test")) { "$begun ticks began, $finished finished, ${ticks.count()} are left" }
        awaitChunk(missing, ChunkStatus.FULL)
        run(1)
        check(begun == 2 && finished == 1 && ticks.count() == 0) { "$begun ticks began, $finished finished, ${ticks.count()} are left" }
    }

    /** The event of a block whose chunk has been unloaded since, and is on its way again, stays in the queue. */
    private fun checkBlockEvent() {
        val pos = untracked(3250, -3001)
        val event = BlockEventData(pos.worldPosition, Blocks.CHEST, 1, 0)
        val events = ServerLevel::class.java.getDeclaredField("blockEvents").apply { isAccessible = true }.get(level) as Set<*>
        level.blockEvent(event.pos(), event.block(), event.paramA(), event.paramB())
        chunks.addTicketAndLoadWithRadius(TicketType.FORCED, pos, 1)
        try {
            check(level.shouldTickBlocksAt(pos.pack())) { "chunk $pos will not tick" }
            Attempt.inFrame { level.runBlockEvents() }
            check(chunks.getChunkNow(pos.x(), pos.z()) == null) { "the server waited for chunk $pos" }
            check(event in events) { "the event is gone although its chunk is not loaded" }
            awaitChunk(pos, ChunkStatus.FULL)
            Attempt.inFrame { level.runBlockEvents() }
            check(event !in events) { "the event still waits" }
        } finally {
            chunks.removeTicketWithRadius(TicketType.FORCED, pos, 1)
        }
    }

    /** They stand still until all the chunks around theirs are there. Then none of their reads next door can miss. */
    private fun checkBlockEntities() {
        val center = untracked(4500, -3001)
        val ring = ChunkPos.rangeClosed(center, 1).toList()
        var ticked = 0
        val ticker = object : TickingBlockEntity {
            override fun tick() {
                ticked++
            }

            override fun isRemoved() = false
            override fun getPos(): BlockPos = center.worldPosition
            override fun getType() = "test"
        }
        val vanadium = VanadiumServer.instance()!!
        // Stages of their own: the level's keeps its answer until its next turn.
        BlockEntityStage(level, ArrayList(), vanadium.frame(), vanadium.scheduler()).tick(ticker)
        check(ticked == 0) { "a block entity ticked in a chunk that is not loaded" }
        chunks.addTicketWithRadius(TicketType.FORCED, center, 1)
        try {
            await("chunk $center to tick") { chunks.isPositionTicking(center.pack()) }
            for (pos in ring) check(chunks.isAvailable(pos.pack(), ChunkStatus.FULL)) { "chunk $pos is not loaded although $center ticks" }
            BlockEntityStage(level, ArrayList(), vanadium.frame(), vanadium.scheduler()).tick(ticker)
            check(ticked == 1) { "the block entity still does not tick" }
        } finally {
            chunks.removeTicketWithRadius(TicketType.FORCED, center, 1)
        }
    }

    /** A command would do its work twice if it started over. */
    private fun checkCommand() {
        val pos = untracked(3300, -3001)
        val at = "${pos.minBlockX} ${pos.minBlockZ}"
        val server = level.server
        check(attempt { server.commands.performPrefixedCommand(server.createCommandSourceStack(), "forceload add $at") }) {
            "a command ended the tick that ran it"
        }
        check(chunks.getChunkNow(pos.x(), pos.z()) != null) { "the command did not wait for its chunk" }
        server.runCommand("forceload remove $at")
    }

    private fun schedule(checks: TickedChecks) {
        scheduleLines(checks)
        scheduleTicks(checks)
    }

    /**
     * Lines of blocks that run into a chunk which is not loaded. Of a redstone line and of a tripwire the near end follows at once, and
     * the far end when its chunk has come. A chain of command blocks waits for the chunk: its first commands must not run twice.
     */
    private fun scheduleLines(checks: TickedChecks) {
        val near = ChunkPos(2700, 2700)
        val far = ChunkPos(2701, 2700)
        val behind = ChunkPos(2699, 2700)
        val edge = BlockPos(near.maxBlockX, 200, near.minBlockZ + 8)
        val line = (-3..2).map { edge.offset(it, 0, 0) }
        val lamp = edge.offset(3, 0, 0)
        val wires = (-1..2).map { edge.offset(it, 0, 3) }
        val hooks = mapOf(edge.offset(-2, 0, 3) to Direction.EAST, edge.offset(3, 0, 3) to Direction.WEST)
        val first = BlockPos(near.minBlockX, 200, near.minBlockZ + 8)
        val chain = mapOf(first to Blocks.COMMAND_BLOCK, first.west() to Blocks.CHAIN_COMMAND_BLOCK)
        checks.then("missing chunks: redstone, a tripwire and commands run into the next chunk") {
            // No block may update its neighbours: that would keep the chunks loaded for a while.
            val flags = Block.UPDATE_CLIENTS or Block.UPDATE_KNOWN_SHAPE or Block.UPDATE_SKIP_ON_PLACE
            for (wire in line) {
                level.setBlock(wire.below(), Blocks.STONE.defaultBlockState(), flags)
                level.setBlock(wire, Blocks.REDSTONE_WIRE.defaultBlockState(), flags)
            }
            level.setBlock(lamp, Blocks.REDSTONE_LAMP.defaultBlockState(), flags)
            for (wire in wires) level.setBlock(wire, Blocks.TRIPWIRE.defaultBlockState(), flags)
            for ((hook, facing) in hooks) {
                level.setBlock(hook, Blocks.TRIPWIRE_HOOK.defaultBlockState().setValue(TripWireHookBlock.FACING, facing), flags)
            }
            for ((pos, block) in chain) {
                level.setBlock(pos, block.defaultBlockState().setValue(CommandBlock.FACING, Direction.WEST), flags)
                val entity = level.getBlockEntity(pos) as CommandBlockEntity
                entity.commandBlock.command = "seed"
                entity.isAutomatic = block === Blocks.CHAIN_COMMAND_BLOCK
                entity.markConditionMet()
            }
        }
        // The far one would stay in memory for as long as the near one does.
        checks.awaitAsync("missing chunks: all are unloaded", 200) {
            listOf(near, far, behind).all { chunks.getChunkNow(it.x(), it.z()) == null }
        }
        checks.then("missing chunks: the near one is wanted") { chunks.addTicketWithRadius(TicketType.FORCED, near, 0) }
        checks.awaitAsync("missing chunks: it is there", 200) { chunks.getChunkNow(near.x(), near.z()) != null }
        checks.then("missing chunks: the line is switched on, and somebody steps on the wire") {
            check(chunks.getChunkNow(far.x(), far.z()) == null) { "the far chunk is loaded, too" }
            level.setBlockAndUpdate(line.first().west(), Blocks.REDSTONE_BLOCK.defaultBlockState())
            val wire = wires.first()
            val whole = attempt { level.getBlockState(wire).entityInside(level, wire, ArmorStand(level, 0.0, 0.0, 0.0), InsideBlockEffectApplier.NOOP, true) }
            check(chunks.getChunkNow(far.x(), far.z()) == null) { "the server waited for the far end" }
            check(line.take(3).map { level.getBlockState(it).getValue(RedstoneWireBlock.POWER) } == listOf(15, 14, 13)) { "the near end is dark" }
            check(whole && level.getBlockState(wire).getValue(TripWireBlock.POWERED)) { "the wire was not pressed" }
            check(level.blockTicks.hasScheduledTick(wire, Blocks.TRIPWIRE)) { "the wire stays pressed for good" }
        }
        checks.awaitAsync("missing chunks: the lamp at the far end lights up, and both hooks have noticed", 200) {
            chunks.getChunkNow(far.x(), far.z())?.getBlockState(lamp)?.getValue(RedstoneLampBlock.LIT) == true &&
                    hooks.keys.all { level.getBlockState(it).getValue(TripWireHookBlock.POWERED) }
        }
        checks.then("missing chunks: the commands run") {
            check(chunks.getChunkNow(behind.x(), behind.z()) == null) { "the chunk behind is loaded, too" }
            val ticks = LevelTicks<Block> { true }
            ticks.addContainer(near, LevelChunkTicks())
            ticks.schedule(ScheduledTick(Blocks.COMMAND_BLOCK, first, 0, 0))
            ScheduledTickStage(VanadiumServer.instance()!!.scheduler()).runDue(listOf(ScheduledTickStage.Source(level, ticks, 0, level::tickBlock)), Pace(least = 1), Long.MAX_VALUE)
            val ran = chain.keys.map { (level.getBlockEntity(it) as CommandBlockEntity).commandBlock.successCount }
            check(ran == listOf(1, 1) && ticks.count() == 0) { "the commands ran $ran times, and ${ticks.count()} ticks are left" }
            chunks.removeTicketWithRadius(TicketType.FORCED, near, 0)
        }
    }

    /** Its tick looks at a block far away. */
    private class Watcher(level: ServerLevel, at: Vec3, private val far: BlockPos) : ArmorStand(level, at.x, at.y, at.z) {
        var begun = 0
        var finished = 0

        override fun tick() {
            begun++
            level().getBlockState(far)
            finished++
        }
    }

    /** The same for an entity that ticks on the server thread, before the wave. */
    private class SerialWatcher(level: ServerLevel, at: Vec3, private val far: BlockPos) : EndCrystal(level, at.x, at.y, at.z) {
        var begun = 0
        var finished = 0

        override fun tick() {
            begun++
            level().getBlockState(far)
            finished++
        }
    }

    private class WatchingPlayer(server: MinecraftServer, level: ServerLevel, profile: GameProfile, information: ClientInformation) :
        ServerPlayer(server, level, profile, information) {
        var far: BlockPos? = null
        var begun = 0
        var finished = 0

        override fun doTick() {
            super.doTick()
            val far = far ?: return
            begun++
            level().getBlockState(far)
            finished++
        }
    }

    private fun scheduleTicks(checks: TickedChecks) {
        val spot = Vec3.atBottomCenterOf(level.respawnData.pos().atY(210))
        val chunk = ChunkPos.containing(BlockPos.containing(spot))
        val floor = BlockPos.containing(spot).below().let { BlockPos.betweenClosed(it.offset(-1, 0, -1), it.offset(1, 0, 1)) }
        val far = List(3) { ChunkPos(3400 + 10 * it, -3001) }
        lateinit var client: TestPlayer
        lateinit var watcher: Watcher
        lateinit var serial: SerialWatcher
        checks.then("missing chunks: a player joins") {
            level.setChunkForced(chunk.x(), chunk.z(), true)
            for (block in floor) level.setBlockAndUpdate(block, Blocks.STONE.defaultBlockState())
            client = TestPlayer(level, "Watcher", spot, recording = false, create = ::WatchingPlayer)
        }
        checks.awaitAsync("missing chunks: their client has loaded", 150) {
            client.player.connection.hasClientLoaded() && level.isPositionEntityTicking(BlockPos.containing(spot))
        }
        fun ticksOfConnection() = ServerGamePacketListenerImpl::class.java.getDeclaredField("tickCount").apply { isAccessible = true }
            .getInt(client.player.connection)
        var connectionTicks = 0
        checks.then("missing chunks: three watch blocks far away") {
            for (pos in far) check(chunks.getVisibleChunkIfPresent(pos.pack()) == null) { "chunk $pos is already tracked" }
            watcher = Watcher(level, spot, far[0].worldPosition)
            serial = SerialWatcher(level, spot, far[1].worldPosition)
            check(level.addFreshEntity(watcher) && level.addFreshEntity(serial)) { "the watchers were not added" }
            (client.player as WatchingPlayer).far = far[2].worldPosition
            connectionTicks = ticksOfConnection()
        }
        var waited = 0
        checks.awaitAsync("missing chunks: they see them", 200) {
            waited++
            val player = client.player as WatchingPlayer
            check(watcher.begun == waited && serial.begun == waited && player.begun == waited) {
                "after $waited ticks they have looked ${watcher.begun}, ${serial.begun} and ${player.begun} times"
            }
            if (waited == 1) check(watcher.finished + serial.finished + player.finished == 0) { "a tick waited for a chunk" }
            check(ticksOfConnection() == connectionTicks + waited) { "the player's connection skipped a tick" }
            watcher.finished > 0 && serial.finished > 0 && player.finished > 0
        }
        checks.then("missing chunks: clean up") {
            watcher.discard()
            serial.discard()
            client.close()
            for (block in floor) level.setBlockAndUpdate(block, Blocks.AIR.defaultBlockState())
            level.setChunkForced(chunk.x(), chunk.z(), false)
        }
    }

    private fun untracked(x: Int, z: Int): ChunkPos {
        val pos = ChunkPos(x, z)
        check(chunks.getChunkNow(x, z) == null && chunks.getVisibleChunkIfPresent(pos.pack()) == null) { "chunk $pos is already tracked" }
        return pos
    }

    private fun attempt(work: () -> Unit): Boolean = Attempt.tick(Consumer<Unit> { work() }, Unit)

    /** Runs [check] on a worker and on the server thread at once. */
    private fun inWave(pool: WorkerPool, check: () -> Unit) {
        val both = CyclicBarrier(2)
        val task = Runnable {
            both.await(10, TimeUnit.SECONDS)
            check()
        }
        pool.runWave(listOf(task, task))
    }

    private fun awaitChunk(pos: ChunkPos, status: ChunkStatus) = await("chunk $pos ($status)") { chunks.isAvailable(pos.pack(), status) }

    private fun await(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        level.server.managedBlock { System.nanoTime() > deadline || condition() }
        check(condition()) { "timed out waiting for $what" }
    }

    companion object {
        fun run(level: ServerLevel) = MissingChunkChecks(level).run()

        fun schedule(level: ServerLevel, checks: TickedChecks) = MissingChunkChecks(level).schedule(checks)
    }
}
