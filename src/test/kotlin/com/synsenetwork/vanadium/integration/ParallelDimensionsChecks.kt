package com.synsenetwork.vanadium.integration

import com.synsenetwork.vanadium.Vanadium
import com.synsenetwork.vanadium.concurrent.Interactions
import com.synsenetwork.vanadium.live.runCommand
import com.synsenetwork.vanadium.stage.ParallelDimensions
import net.minecraft.core.BlockPos
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.entity.EntitySpawnReason
import net.minecraft.world.entity.EntityTypes
import net.minecraft.world.entity.animal.pig.Pig
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity
import net.minecraft.world.level.block.entity.FurnaceBlockEntity

/**
 * Live check for `parallelDimensions`: forces chunks, spawns entities, lights furnaces,
 * and schedules block ticks simultaneously in Overworld, Nether, and End, then verifies all three
 * dimensions tick together cleanly with zero interaction cycles or timeouts.
 */
internal object ParallelDimensionsChecks {
    private class Fixture(
        val level: ServerLevel,
        val chunkX: Int,
        val chunkZ: Int,
        val furnacePos: BlockPos,
        val pigs: MutableList<Pig> = ArrayList(),
        var initialTickCounts: IntArray = IntArray(0),
    )

    fun schedule(server: MinecraftServer, checks: TickedChecks) {
        val fixtures = ArrayList<Fixture>()
        var batchesBefore = 0L
        var unprotectedBefore = 0L
        var ticks = 0
        var previous = true

        checks.then("enable parallelDimensions and force Overworld, Nether, and End chunks") {
            previous = Vanadium.config.parallelDimensions
            check(server.runCommand("vanadium set parallelDimensions on") == 1) { "failed to enable parallelDimensions" }
            check(Vanadium.config.parallelDimensions) { "parallelDimensions did not turn on" }

            val keys = listOf(Level.OVERWORLD, Level.NETHER, Level.END)
            for (key in keys) {
                val level = checkNotNull(server.getLevel(key)) { "missing level $key" }
                val cx = 200
                val cz = 200
                level.setChunkForced(cx, cz, true)
                level.getChunk(cx, cz)
                val furnacePos = BlockPos((cx shl 4) + 2, 80, (cz shl 4) + 2)
                fixtures.add(Fixture(level, cx, cz, furnacePos))
            }
        }

        checks.awaitAsync("Overworld, Nether, and End chunks to reach entity-ticking", 100) {
            fixtures.all { it.level.isPositionEntityTicking(it.furnacePos) }
        }

        checks.then("spawn pigs, furnaces, and scheduled ticks in all three dimensions") {
            batchesBefore = ParallelDimensions.multiDimensionTicks
            unprotectedBefore = Interactions.timeouts + Interactions.cycles
            for (f in fixtures) {
                val level = f.level
                val baseX = f.chunkX shl 4
                val baseZ = f.chunkZ shl 4
                val y = 80
                for (dx in 0..4) for (dz in 0..4) {
                    level.setBlock(BlockPos(baseX + dx, y - 1, baseZ + dz), Blocks.STONE.defaultBlockState(), 3)
                    for (dy in 0..2) {
                        level.setBlock(BlockPos(baseX + dx, y + dy, baseZ + dz), Blocks.AIR.defaultBlockState(), 3)
                    }
                }
                level.setBlock(f.furnacePos, Blocks.FURNACE.defaultBlockState(), 3)
                val furnace = level.getBlockEntity(f.furnacePos) as FurnaceBlockEntity
                furnace.setItem(0, ItemStack(Items.RAW_IRON, 4))
                furnace.setItem(1, ItemStack(Items.COAL, 4))
                level.scheduleTick(BlockPos(baseX + 1, y - 1, baseZ + 1), Blocks.STONE, 2)

                repeat(6) { i ->
                    val pig = EntityTypes.PIG.create(level, EntitySpawnReason.COMMAND)!!
                    pig.setPos(baseX + 1.5 + (i % 3), y.toDouble(), baseZ + 1.5 + (i / 3))
                    check(level.addFreshEntity(pig)) { "could not spawn pig in ${level.dimension().identifier()}" }
                    f.pigs.add(pig)
                }
                f.initialTickCounts = IntArray(f.pigs.size) { f.pigs[it].tickCount }
            }
        }

        checks.await("all three dimensions advance under parallelDimensions", ticks = 25) {
            ticks++
            ticks >= 10
        }

        checks.then("verify multi-dimension progress and restore config") {
            try {
                val batched = ParallelDimensions.multiDimensionTicks - batchesBefore
                check(batched >= 5L) { "expected >= 5 batched multi-dimension ticks, got $batched" }
                check(Interactions.timeouts + Interactions.cycles == unprotectedBefore) {
                    "unprotected interactions during parallelDimensions"
                }
                for (f in fixtures) {
                    val dim = f.level.dimension().identifier()
                    val tickedPigs = f.pigs.indices.count { f.pigs[it].tickCount > f.initialTickCounts[it] }
                    check(tickedPigs == f.pigs.size) { "$dim: only $tickedPigs/${f.pigs.size} pigs ticked" }
                    val furnace = f.level.getBlockEntity(f.furnacePos) as? AbstractFurnaceBlockEntity
                    check(furnace != null && furnace.getItem(1).count < 4) {
                        "$dim: furnace did not consume fuel (block entity did not tick)"
                    }
                }
                println("PARALLEL_DIMENSIONS_CHECKS_PASSED dims=${fixtures.size} batchedTicks=$batched")
            } finally {
                for (f in fixtures) {
                    f.pigs.forEach { it.discard() }
                    f.level.setBlock(f.furnacePos, Blocks.AIR.defaultBlockState(), 3)
                    f.level.setChunkForced(f.chunkX, f.chunkZ, false)
                }
                server.runCommand("vanadium set parallelDimensions ${if (previous) "on" else "off"}")
            }
        }
    }
}
