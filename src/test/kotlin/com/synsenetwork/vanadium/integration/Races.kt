package com.synsenetwork.vanadium.integration

import com.synsenetwork.vanadium.concurrent.InteractionAccess
import com.synsenetwork.vanadium.concurrent.Interactions
import com.synsenetwork.vanadium.tick.WorkerPool
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import net.minecraft.core.BlockPos
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.EntitySpawnReason
import net.minecraft.world.entity.EntityType
import net.minecraft.world.entity.Mob
import net.minecraft.world.entity.ai.goal.Goal
import net.minecraft.world.entity.ai.goal.GoalSelector
import net.minecraft.world.entity.item.ItemEntity
import net.minecraft.world.entity.player.Player
import net.minecraft.world.item.Item
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.phys.AABB

/**
 * Rounds in which [RACERS] ticks of one entity wave do something in the same instant, each on its own thread. A round tells
 * whether everything is there exactly once afterwards.
 */
internal class Races private constructor(val level: ServerLevel, private val pool: WorkerPool) {
    private val broken = LinkedHashMap<String, Int>()

    /** Whether one of the round's ticks threw something, which the wave logs and leaves behind. */
    @Volatile private var failed = false

    /** Between rounds only players stay in [AREA]. Where gates decide who does what when, one round is enough. */
    fun race(name: String, rounds: Int = ROUNDS, round: (Int) -> Boolean) {
        var failures = 0
        clear()
        repeat(rounds) { i ->
            failed = false
            val whole = round(i)
            clear()
            if (failed || !whole || !isClear()) failures++
        }
        println("RACE name=$name rounds=$rounds broken=$failures")
        if (failures > 0) broken[name] = failures
    }

    /** Ticks [racers], [RACERS] of them, in which all start [body] together. */
    fun <T : Entity> together(racers: List<T>, body: (T) -> Unit) {
        val start = StartingLine()
        wave(racers.map { racer ->
            tick(racer) {
                start.await()
                body(racer)
            }
        })
    }

    /** An entity wave. No more than [RACERS] of its [tasks], mostly a [tick] each, may wait for one another. */
    fun wave(tasks: List<Runnable>) = Interactions.runWave({ pool.runWave(tasks) }, pool)

    fun tick(entity: Entity, body: () -> Unit) = Runnable {
        Interactions.tick(entity) {
            try {
                body()
            } catch (failure: Throwable) {
                failed = true
                throw failure
            }
        }
    }

    /** Runs [body] on [RACERS] threads together while no entity ticks, as block entities in several regions do. */
    fun inRegions(body: (Int) -> Unit) {
        val start = StartingLine()
        pool.runWave(List(RACERS) { racer ->
            Runnable {
                start.await()
                body(racer)
            }
        })
    }

    /** A barrier alone wakes the threads microseconds apart, longer than most of what they race for takes. */
    private class StartingLine {
        private val arrived = CyclicBarrier(RACERS)
        private val awake = AtomicInteger()

        fun await() {
            arrived.await(10, TimeUnit.SECONDS)
            awake.incrementAndGet()
            while (awake.get() < RACERS) Thread.onSpinWait()
        }
    }

    /** Not added to the level: they only run what a round calls. */
    fun <T : Entity> racers(type: EntityType<T>, count: Int = RACERS): List<T> = List(count) { create(type) }

    fun <T : Entity> create(type: EntityType<T>): T =
        checkNotNull(type.create(level, EntitySpawnReason.COMMAND)).apply { setPos(ORIGIN.x + 0.5, ORIGIN.y.toDouble(), ORIGIN.z + 0.5) }

    /** How many items lie around, of all kinds or of [kind]. */
    fun dropped(kind: Item? = null): Int =
        level.getEntitiesOfClass(ItemEntity::class.java, AREA) { kind == null || it.item.`is`(kind) }.sumOf { it.item.count }

    private fun clear() {
        for (pos in BlockPos.betweenClosed(ORIGIN.offset(-3, -2, -3), ORIGIN.offset(3, 4, 3))) {
            if (!level.getBlockState(pos).isAir) level.setBlock(pos, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS or Block.UPDATE_KNOWN_SHAPE)
        }
        for (entity in level.getEntitiesOfClass(Entity::class.java, AREA) { it !is Player }) entity.discard()
    }

    /** Whether everything has left completely: what is in no section any more could not be discarded, and what is gone must not tick. */
    private fun isClear(): Boolean =
        level.allEntities.none { it !is Player && it.boundingBox.intersects(AREA) } &&
            level.chunkSource.chunkMap.entityMap.values.none { it.entity.isRemoved } &&
            level.entityTickList.active.values.none { it.isRemoved }

    companion object {
        const val RACERS = 4
        private const val ROUNDS = 400
        val ORIGIN = BlockPos(8, 150, 8)
        val AREA: AABB = AABB(ORIGIN).inflate(6.0)

        fun run(level: ServerLevel, races: Races.() -> Unit) {
            val unprotected = Interactions.timeouts + Interactions.cycles
            // Elsewhere a round would find nothing of what it did.
            withTickingChunk(level, ORIGIN) {
                WorkerPool(RACERS - 1).use { pool ->
                    val all = Races(level, pool)
                    all.races()
                    check(all.broken.isEmpty()) { "ticks racing for one thing duplicated or lost something: ${all.broken}" }
                }
            }
            check(Interactions.timeouts + Interactions.cycles == unprotected) { "a tick wrote unprotected" }
        }

        fun await(gate: CountDownLatch) = check(gate.await(10, TimeUnit.SECONDS)) { "a gate stayed closed" }

        /** The rest of a tick for which others wait. */
        fun busy() {
            val end = System.nanoTime() + TimeUnit.MICROSECONDS.toNanos(50)
            while (System.nanoTime() < end) Thread.onSpinWait()
        }

        /** Returns when another thread waits for [entity]'s tick to end. */
        fun awaitWriter(entity: Entity) {
            val lock = (entity as InteractionAccess).`vanadium$tickLock`()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (!lock.hasQueuedThreads()) {
                check(System.nanoTime() < deadline) { "nobody waited for the tick of $entity" }
                Thread.onSpinWait()
            }
        }

        fun goal(mob: Mob, name: String): Goal {
            val selector = Mob::class.java.getDeclaredField("goalSelector").apply { isAccessible = true }.get(mob) as GoalSelector
            return selector.availableGoals.map { it.goal }.first { it.javaClass.simpleName == name }
        }
    }
}
