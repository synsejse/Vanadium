package com.synsenetwork.vanadium.integration

import com.synsenetwork.vanadium.concurrent.Interactions
import java.util.Collections
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents
import net.minecraft.core.BlockPos
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.entity.EntityTypes
import net.minecraft.world.entity.animal.pig.Pig
import net.minecraft.world.entity.item.FallingBlockEntity
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.entity.FurnaceBlockEntity
import net.minecraft.world.level.block.entity.TickingBlockEntity

/**
 * One frame ticks every level, one step after the other: what a step does in any of the three dimensions comes before the next
 * step in all of them. In each a scheduled block tick, a block event, a crowd of pigs and a burning furnace get their turn.
 */
internal object FrameChecks {
    private const val CHUNK = 200
    private const val FLOOR = 80

    private class Fixture(val level: ServerLevel, val furnace: BlockPos, val sand: BlockPos) {
        val pigs = ArrayList<Pig>()
        lateinit var ticker: Ticker
    }

    /** What this check sees of a frame, in vanilla's order. */
    private enum class Step { START, SCHEDULED_TICK, BLOCK_EVENT, ENTITY, BLOCK_ENTITY, END }

    /** (server tick, step), in the order they happened. */
    private val order = Collections.synchronizedList(ArrayList<Pair<Int, Step>>())
    private var recording = false

    private fun note(level: Level, step: Step) {
        if (recording) order.add(level.server!!.tickCount to step)
    }

    private class Probe(level: ServerLevel) : Pig(EntityTypes.PIG, level) {
        override fun tick() {
            note(level(), Step.ENTITY)
            super.tick()
        }
    }

    private class Furnace(private val server: ServerLevel, at: BlockPos) : FurnaceBlockEntity(at, server.getBlockState(at)) {
        override fun triggerEvent(b0: Int, b1: Int): Boolean {
            note(server, Step.BLOCK_EVENT)
            return true
        }
    }

    private class Ticker(private val level: ServerLevel, private val at: BlockPos) : TickingBlockEntity {
        var removed = false

        override fun tick() {
            note(level, Step.BLOCK_ENTITY)
        }

        override fun isRemoved() = removed
        override fun getPos() = at
        override fun getType() = "vanadium:frame_check"
    }

    fun schedule(server: MinecraftServer, checks: TickedChecks) {
        val fixtures = ArrayList<Fixture>()
        var unprotected = 0L
        ServerTickEvents.START_LEVEL_TICK.register { note(it, Step.START) }
        ServerTickEvents.END_LEVEL_TICK.register { note(it, Step.END) }
        // The sand's tick makes it fall.
        ServerEntityEvents.ENTITY_LOAD.register { entity, level -> if (entity is FallingBlockEntity) note(level, Step.SCHEDULED_TICK) }

        checks.then("force a chunk in every dimension") {
            for (key in listOf(Level.OVERWORLD, Level.NETHER, Level.END)) {
                val level = checkNotNull(server.getLevel(key)) { "missing level $key" }
                level.setChunkForced(CHUNK, CHUNK, true)
                level.getChunk(CHUNK, CHUNK)
                val corner = BlockPos(CHUNK shl 4, FLOOR, CHUNK shl 4)
                fixtures.add(Fixture(level, corner.offset(2, 0, 2), corner.offset(8, 6, 8)))
            }
        }
        checks.awaitAsync("the chunks to tick entities", 100) {
            fixtures.all { it.level.isPositionEntityTicking(it.furnace) }
        }
        checks.then("place pigs, a furnace, falling sand and a ticker in each") {
            unprotected = Interactions.timeouts + Interactions.cycles
            for (fixture in fixtures) {
                val level = fixture.level
                for (x in 0..15) for (z in 0..15) {
                    val column = BlockPos((CHUNK shl 4) + x, FLOOR, (CHUNK shl 4) + z)
                    level.setBlock(column.below(), Blocks.STONE.defaultBlockState(), 2)
                    for (y in 0..8) level.setBlock(column.above(y), Blocks.AIR.defaultBlockState(), 2)
                }
                level.setBlock(fixture.furnace, Blocks.FURNACE.defaultBlockState(), 3)
                val furnace = Furnace(level, fixture.furnace)
                level.setBlockEntity(furnace)
                furnace.setItem(0, ItemStack(Items.RAW_IRON, 4))
                furnace.setItem(1, ItemStack(Items.COAL, 4))
                level.blockEvent(fixture.furnace, Blocks.FURNACE, 0, 0)
                // Placing it schedules the block tick that makes it fall.
                level.setBlock(fixture.sand, Blocks.SAND.defaultBlockState(), 3)
                repeat(6) { i ->
                    val pig = Probe(level)
                    pig.setPos(fixture.furnace.x + 2.5 + i % 3, FLOOR.toDouble(), fixture.furnace.z + 2.5 + i / 3)
                    check(level.addFreshEntity(pig)) { "could not spawn a pig in ${level.dimension().identifier()}" }
                    fixture.pigs.add(pig)
                }
                fixture.ticker = Ticker(level, fixture.furnace)
                level.addBlockEntityTicker(fixture.ticker)
            }
            recording = true
        }
        checks.await("every pig to tick ten times", 25) { fixtures.all { it.pigs.all { pig -> pig.tickCount >= 10 } } }
        checks.then("check what ticked, and in which order") {
            recording = false
            try {
                check(Interactions.timeouts + Interactions.cycles == unprotected) { "an interaction ran unprotected" }
                for (fixture in fixtures) {
                    val name = fixture.level.dimension().identifier()
                    val furnace = fixture.level.getBlockEntity(fixture.furnace) as FurnaceBlockEntity
                    check(furnace.getItem(1).count < 4) { "$name: the furnace burned nothing" }
                    check(fixture.level.getBlockState(fixture.sand).isAir) { "$name: the sand did not fall" }
                }
                val ticks = synchronized(order) { order.groupBy({ it.first }, { it.second }) }
                for (steps in ticks.values) check(steps == steps.sorted()) { "a level went ahead of the others: $steps" }
                for (step in Step.entries) check(ticks.values.any { step in it }) { "no $step was seen" }
                val full = ticks.values.filter { it.count { step -> step == Step.BLOCK_ENTITY } == fixtures.size }
                check(full.size >= 5) { "only ${full.size} ticks reached every level" }
                println("FRAME_CHECKS_PASSED levels=${fixtures.size} ticks=${full.size}")
            } finally {
                for (fixture in fixtures) {
                    fixture.pigs.forEach { it.discard() }
                    fixture.ticker.removed = true
                    fixture.level.setBlock(fixture.furnace, Blocks.AIR.defaultBlockState(), 3)
                    fixture.level.setChunkForced(CHUNK, CHUNK, false)
                }
                order.clear()
            }
        }
    }
}
