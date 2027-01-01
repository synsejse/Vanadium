package com.synsenetwork.vanadium.integration

import com.synsenetwork.vanadium.navigation.BlockChangesAccess
import com.synsenetwork.vanadium.navigation.NavigationAccess
import net.minecraft.core.BlockPos
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.entity.EntityTypes
import net.minecraft.world.entity.Mob
import net.minecraft.world.entity.ai.navigation.PathNavigation
import net.minecraft.world.entity.animal.pig.Pig
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.levelgen.Heightmap
import net.minecraft.world.level.pathfinder.Path

/** A mob on its way finds a new path when a block changes near the old one, looking for changes in its own tick. */
internal object NavigationChecks {
    private const val LENGTH = 10

    /** The chunk in x and z for the pig that ticks. */
    private const val CHUNK = 210
    private const val FLOOR = 80
    private val lastRecompute = PathNavigation::class.java.getDeclaredField("timeLastRecompute").apply { isAccessible = true }

    fun run(level: ServerLevel) {
        val changes = (level as BlockChangesAccess).`vanadium$blockChanges`()
        val ground = level.getHeight(Heightmap.Types.MOTION_BLOCKING, 8, 8)
        val start = BlockPos(3, ground, 8)
        val onPath = start.east(LENGTH / 2)

        /**
         * Whether a pig that walks from [start] when [change] happens finds a new path at its next look, for which it is late by
         * [missed] publications: changes far away.
         */
        fun recomputes(missed: Int = 0, change: () -> Unit): Boolean {
            val pig = walkingPig(level, start)
            changes.publish()
            pig.look()
            val path = checkNotNull(pig.navigation.path) { "the pig lost its path before anything changed" }
            change()
            pig.look()
            check(pig.navigation.path === path, "a change was seen before it was published")
            changes.publish()
            repeat(missed) {
                changes.note(start.offset(0, 0, 200))
                changes.publish()
            }
            pig.look()
            val again = pig.navigation.path
            if (again != null && again !== path) {
                val passed = (0 until again.nodeCount).map(again::getNodePos)
                check(level.getBlockState(onPath).isAir || onPath !in passed, "the new path leads through the new block")
            }
            return again !== path
        }

        val before = level.getBlockState(onPath)
        fun place(state: BlockState) {
            val old = level.getBlockState(onPath)
            level.setBlock(onPath, state, Block.UPDATE_ALL)
            // This chunk does not tick yet, so setBlock left this out.
            level.sendBlockUpdated(onPath, old, state, Block.UPDATE_ALL)
        }
        try {
            check(!recomputes {}, "a path was recomputed without a change")
            check(recomputes { place(Blocks.STONE.defaultBlockState()) }, "a new block on the path went unnoticed")
            check(recomputes { place(before) }, "a removed block went unnoticed")
            check(!recomputes { place(Blocks.TORCH.defaultBlockState()) }, "a block without collision made a mob recompute")
            level.setBlock(onPath, before, Block.UPDATE_ALL)
            check(!recomputes { changes.note(start.offset(0, 0, 200)) }, "a far change made a mob recompute")
            check(!recomputes(missed = 30) {}, "a mob that had to wait looked for a new path without a reason")
            check(recomputes(missed = 30) { place(Blocks.STONE.defaultBlockState()) }, "a mob that had to wait missed a change")
            level.setBlock(onPath, before, Block.UPDATE_ALL)
            check(recomputes(missed = 100) {}, "a mob that missed more than is known kept its path")
        } finally {
            level.setBlock(onPath, before, Block.UPDATE_ALL)
        }
        println("NAVIGATION_CHECKS_PASSED")
    }

    /** The same in real ticks, which publish the changes and have each mob look. */
    fun schedule(level: ServerLevel, checks: TickedChecks) {
        val start = BlockPos((CHUNK shl 4) + 2, FLOOR, (CHUNK shl 4) + 8)
        val block = start.east(LENGTH - 2)
        lateinit var pig: Mob
        lateinit var path: Path
        checks.then("force a chunk for a walking pig") { level.setChunkForced(CHUNK, CHUNK, true) }
        checks.awaitAsync("the pig's chunk to tick entities", 100) { level.isPositionEntityTicking(start) }
        checks.then("a pig sets out") {
            for (x in 0..15) for (z in 0..15) {
                val column = BlockPos((CHUNK shl 4) + x, FLOOR, (CHUNK shl 4) + z)
                level.setBlock(column.below(), Blocks.STONE.defaultBlockState(), Block.UPDATE_CLIENTS)
                for (y in 0..3) level.setBlock(column.above(y), Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS)
            }
            pig = walkingPig(level, start)
            // It does nothing but walk.
            pig.removeAllGoals { true }
            check(level.addFreshEntity(pig)) { "the pig was not added" }
        }
        checks.then("a block falls on its way") {
            path = checkNotNull(pig.navigation.path) { "the pig stopped at ${pig.position()}" }
            level.setBlockAndUpdate(block, Blocks.STONE.defaultBlockState())
        }
        checks.await("the pig to find a way around it", 5) { pig.navigation.path !== path }
        checks.then("the way around") {
            val way = checkNotNull(pig.navigation.path) { "the pig gave up" }
            check((0 until way.nodeCount).none { way.getNodePos(it) == block }) { "the new way leads through the block" }
            pig.discard()
            level.setBlockAndUpdate(block, Blocks.AIR.defaultBlockState())
            level.setChunkForced(CHUNK, CHUNK, false)
            println("NAVIGATION_TICK_CHECKS_PASSED")
        }
    }

    private fun Mob.look() {
        // Vanilla puts off a recomputation within 20 ticks of the last one, and this world is younger than that.
        lastRecompute.setLong(navigation, level().gameTime - 21)
        (navigation as NavigationAccess).`vanadium$lookForBlockChanges`()
    }

    /** Not in the level, so nothing but this check ticks it. */
    private fun walkingPig(level: ServerLevel, start: BlockPos): Mob {
        val pig = Pig(EntityTypes.PIG, level)
        pig.setPos(start.x + 0.5, start.y.toDouble(), start.z + 0.5)
        pig.setOnGround(true)
        check(pig.navigation.moveTo(start.x + LENGTH + 0.5, start.y.toDouble(), start.z + 0.5, 1.0), "the pig found no path")
        return pig
    }
}
