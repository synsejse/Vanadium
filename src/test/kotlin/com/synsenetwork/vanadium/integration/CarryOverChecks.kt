package com.synsenetwork.vanadium.integration

import com.mojang.authlib.GameProfile
import com.synsenetwork.vanadium.Vanadium
import com.synsenetwork.vanadium.live.TestPlayer
import java.util.concurrent.atomic.AtomicInteger
import net.minecraft.core.BlockPos
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ClientInformation
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.EntityTypes
import net.minecraft.world.entity.animal.pig.Pig
import net.minecraft.world.level.block.entity.TickingBlockEntity
import net.minecraft.world.phys.Vec3

/**
 * With more to tick than fits into a frame, pigs and block entities take turns, each as often as the others, while the
 * player ticks every time; with `carryOver` off everything ticks every time.
 */
internal class CarryOverChecks private constructor(private val level: ServerLevel) {
    private class Player(server: MinecraftServer, level: ServerLevel, profile: GameProfile, information: ClientInformation) :
        ServerPlayer(server, level, profile, information) {
        var ticks = 0

        override fun tick() {
            ticks++
            super.tick()
        }
    }

    private class SlowPig(level: ServerLevel) : Pig(EntityTypes.PIG, level) {
        val ticks = AtomicInteger()

        override fun tick() {
            ticks.incrementAndGet()
            spin(PIG_NANOS)
        }
    }

    private class SlowBlockEntity(private val at: BlockPos) : TickingBlockEntity {
        var ticks = 0
        var removed = false

        override fun tick() {
            ticks++
            spin(BLOCK_ENTITY_NANOS)
        }

        override fun isRemoved() = removed
        override fun getPos() = at
        override fun getType() = "vanadium:carry_over_check"
    }

    /** What had ticked how often at some time. */
    private class Counts(val frames: Int, val player: Int, val pigs: List<Int>, val blockEntities: List<Int>)

    private val spot = Vec3.atBottomCenterOf(level.respawnData.pos().atY(200))
    /** Not where the player is: a crowd squashes what stands in it. */
    private val crowd = spot.add(6.0, 0.0, 0.0)
    private val pigs = ArrayList<SlowPig>()
    private val blockEntities = ArrayList<SlowBlockEntity>()
    private lateinit var client: TestPlayer
    private lateinit var before: Counts

    private fun count() = Counts(level.server.tickCount, (client.player as Player).ticks, pigs.map { it.ticks.get() }, blockEntities.map { it.ticks })

    private fun schedule(checks: TickedChecks) {
        checks.then("carry-over: a player joins") {
            client = TestPlayer(level, "Unhindered", spot, create = ::Player)
            client.player.abilities.mayfly = true
            client.player.abilities.flying = true
        }
        checks.awaitAsync("carry-over: the player's client has loaded", 100) {
            client.player.connection.hasClientLoaded() && level.isPositionEntityTicking(BlockPos.containing(crowd))
        }
        checks.then("carry-over: more pigs and block entities come than a frame has time for") {
            check(Vanadium.config().carryOver, "carryOver is off")
            repeat(PIGS) {
                val pig = SlowPig(level)
                pig.setPersistenceRequired()
                pig.setPos(crowd)
                check(level.addFreshEntity(pig), "a pig was not added")
                pigs.add(pig)
            }
            repeat(BLOCK_ENTITIES) {
                val blockEntity = SlowBlockEntity(BlockPos.containing(crowd))
                level.addBlockEntityTicker(blockEntity)
                blockEntities.add(blockEntity)
            }
        }
        checks.awaitAsync("carry-over: the frame learns what they cost", 150) { pigs.all { it.ticks.get() >= 3 } }
        checks.then("carry-over: count from here") { before = count() }
        checks.awaitAsync("carry-over: $FRAMES frames", FRAMES) { level.server.tickCount - before.frames == FRAMES }
        checks.then("carry-over: they took turns") {
            // This step's own frame, for which the server sprints and waits for nothing, belongs to all of them.
            val now = count()
            val frames = now.frames - before.frames
            check(now.player - before.player == frames) { "the player ticked ${now.player - before.player} times in $frames frames" }
            checkTurns("pigs", before.pigs.zip(now.pigs) { from, to -> to - from }, frames)
            checkTurns("block entities", before.blockEntities.zip(now.blockEntities) { from, to -> to - from }, frames)
            Vanadium.config().carryOver = false
            before = now
        }
        checks.awaitAsync("carry-over: without it", 5) { level.server.tickCount - before.frames == 5 }
        checks.then("carry-over: without it nothing waits") {
            Vanadium.config().carryOver = true
            val now = count()
            val frames = now.frames - before.frames
            check(now.player - before.player == frames, "the player missed a tick")
            check(before.pigs.zip(now.pigs).all { (from, to) -> to - from == frames }, "a pig missed a tick")
            check(before.blockEntities.zip(now.blockEntities).all { (from, to) -> to - from == frames }, "a block entity missed a tick")
            pigs.forEach { it.discard() }
            blockEntities.forEach { it.removed = true }
            client.close()
        }
    }

    private fun checkTurns(what: String, ticks: List<Int>, frames: Int) {
        check(ticks.average() < frames * 0.9) { "the $what had time to tick ${ticks.average()} times in $frames frames" }
        check(ticks.min() >= 2 && ticks.max() - ticks.min() <= 2) { "some $what ticked ${ticks.min()} times, others ${ticks.max()} times" }
        println("CARRY_OVER_CHECKS_PASSED $what ticked ${ticks.min()} to ${ticks.max()} times in $frames frames")
    }

    companion object {
        /** On eight threads 100 ms a frame. */
        private const val PIGS = 400
        private const val PIG_NANOS = 2_000_000L

        /** All on the server thread: 60 ms a frame. */
        private const val BLOCK_ENTITIES = 1_500
        private const val BLOCK_ENTITY_NANOS = 40_000L
        private const val FRAMES = 40

        private fun spin(nanos: Long) {
            val until = System.nanoTime() + nanos
            while (System.nanoTime() < until) Thread.onSpinWait()
        }

        fun schedule(level: ServerLevel, checks: TickedChecks) = CarryOverChecks(level).schedule(checks)
    }
}
