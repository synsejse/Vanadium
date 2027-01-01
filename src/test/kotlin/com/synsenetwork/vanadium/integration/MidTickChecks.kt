package com.synsenetwork.vanadium.integration

import com.synsenetwork.vanadium.concurrent.InteractionAccess
import com.synsenetwork.vanadium.concurrent.Interactions
import com.synsenetwork.vanadium.concurrent.Interactions.Write
import com.synsenetwork.vanadium.integration.Races.Companion.ORIGIN
import com.synsenetwork.vanadium.integration.Races.Companion.await
import com.synsenetwork.vanadium.integration.Races.Companion.awaitWriter
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.EntityTypes
import net.minecraft.world.entity.animal.pig.Pig
import net.minecraft.world.entity.monster.Shulker
import net.minecraft.world.entity.vehicle.boat.Boat
import net.minecraft.world.item.Items
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.gameevent.GameEvent

/** What others do to an entity in the middle of its tick. Gates hold every step. */
internal object MidTickChecks {
    fun run(level: ServerLevel) {
        Races.run(level) {
            race("pickedUp", rounds = 1) { pickedUp() }
            race("pulledOff", rounds = 1) { pulledOff() }
            race("shulkerLid", rounds = 1) { shulkerLid() }
            race("allayMusic", rounds = 1) { allayMusic() }
        }
        println("MID_TICK_CHECKS_PASSED")
    }

    /**
     * A boat picks up a pig that is just hitting somebody, and ticks its passengers. The pig's own tick is not over, so it does
     * not tick as a passenger too, and the rest of its tick waits until the boat's is over.
     */
    private fun Races.pickedUp(): Boolean {
        val victim = create(EntityTypes.PIG)
        val hitting = CountDownLatch(1)
        val aboard = CountDownLatch(1)
        val rides = AtomicInteger()
        val boatDone = AtomicBoolean()
        val waited = AtomicBoolean()
        val pig = object : Pig(EntityTypes.PIG, level) {
            override fun rideTick() {
                rides.incrementAndGet()
            }
        }
        val boat = object : Boat(EntityTypes.OAK_BOAT, level, { Items.OAK_BOAT }) {
            override fun tick() {
                await(hitting)
                check(pig.startRiding(this, true, false)) { "the pig cannot ride" }
                aboard.countDown()
            }
        }
        add(pig, boat)
        wave(listOf(
            tick(pig) {
                check(Interactions.enter(victim, Write.HURT)) { "the victim needs no scope" }
                try {
                    hitting.countDown()
                    await(aboard)
                } finally {
                    Interactions.exit()
                }
                waited.set(boatDone.get())
            },
            tick(boat) {
                level.tickNonPassenger(boat)
                awaitWriter(boat)
                boatDone.set(true)
            },
        ))
        return pig.vehicle === boat && rides.get() == 0 && waited.get()
    }

    /**
     * Somebody pulls a pig off its boat while it ticks as a passenger and is hitting somebody. It goes on as the owner of itself
     * alone. Its own task, which finds it without a vehicle now, does not tick it at the same time.
     */
    private fun Races.pulledOff(): Boolean {
        val victim = create(EntityTypes.PIG)
        val hitting = CountDownLatch(1)
        val alone = CountDownLatch(1)
        val refused = CountDownLatch(1)
        val ownTicks = AtomicInteger()
        val ownsItself = AtomicBoolean()
        val ownsBoat = AtomicBoolean()
        val boat = object : Boat(EntityTypes.OAK_BOAT, level, { Items.OAK_BOAT }) {
            override fun tick() {}
        }
        val pig = object : Pig(EntityTypes.PIG, level) {
            override fun rideTick() {
                check(Interactions.enter(victim, Write.HURT)) { "the victim needs no scope" }
                try {
                    hitting.countDown()
                    await(refused)
                } finally {
                    Interactions.exit()
                }
                ownsItself.set(isOwned(this) && !isOwned(boat))
            }
        }
        add(pig, boat)
        check(pig.startRiding(boat, true, false)) { "the pig cannot ride" }
        wave(listOf(
            tick(boat) {
                level.tickNonPassenger(boat)
                ownsBoat.set(isOwned(boat) && !isOwned(pig))
            },
            tick(create(EntityTypes.PIG)) {
                await(hitting)
                pig.stopRiding()
                alone.countDown()
            },
            Runnable {
                await(alone)
                tick(pig) { ownTicks.incrementAndGet() }.run()
                refused.countDown()
            },
        ))
        return pig.vehicle == null && ownTicks.get() == 0 && ownsItself.get() && ownsBoat.get()
    }

    /** A lid lifts a pig that is just taking a step: it ends up further, and higher. */
    private fun Races.shulkerLid(): Boolean {
        val shulker = create(EntityTypes.SHULKER)
        PEEK.setFloat(shulker, 0.5f)
        val pig = create(EntityTypes.PIG)
        pig.setPos(pig.position().add(0.0, 1.25, 0.0))
        add(pig)
        val from = pig.position()
        val stepping = CountDownLatch(1)
        wave(listOf(
            tick(pig) {
                stepping.countDown()
                awaitWriter(pig)
                pig.setPos(from.add(1.0, 0.0, 0.0))
            },
            tick(shulker) {
                await(stepping)
                LIFT.invoke(shulker)
            },
        ))
        return pig.position() == from.add(1.0, 0.5, 0.0)
    }

    /**
     * The music stops near an allay whose own tick causes an event. Both need the listeners of the section. Neither may wait
     * for the other, which [Races.run] would count as a timeout.
     */
    private fun Races.allayMusic(): Boolean {
        val jukebox = ORIGIN.below()
        level.setBlock(jukebox, Blocks.JUKEBOX.defaultBlockState(), 2)
        val allay = create(EntityTypes.ALLAY)
        add(allay)
        allay.setJukeboxPlaying(jukebox, true)
        check(allay.isDancing) { "the allay does not dance" }
        val dancing = CountDownLatch(1)
        val stopped = AtomicBoolean()
        val lock = (allay as InteractionAccess).`vanadium$tickLock`()
        wave(listOf(
            tick(allay) {
                dancing.countDown()
                while (!stopped.get() && !lock.hasQueuedThreads()) Thread.onSpinWait()
                level.gameEvent(allay, GameEvent.STEP, allay.position())
            },
            tick(create(EntityTypes.PIG)) {
                await(dancing)
                level.gameEvent(null, GameEvent.JUKEBOX_STOP_PLAY, jukebox)
                stopped.set(true)
            },
        ))
        return !allay.isDancing
    }

    private fun Races.add(vararg entities: Entity) {
        for (entity in entities) {
            if (entity.position().lengthSqr() == 0.0) entity.setPos(ORIGIN.x + 0.5, ORIGIN.y.toDouble(), ORIGIN.z + 0.5)
            check(level.addFreshEntity(entity)) { "$entity was not added" }
        }
    }

    private fun isOwned(entity: Entity) = (entity as InteractionAccess).`vanadium$tickLock`().isHeldByCurrentThread

    private val PEEK = Shulker::class.java.getDeclaredField("currentPeekAmount").apply { isAccessible = true }
    private val LIFT = Shulker::class.java.getDeclaredMethod("onPeekAmountChange").apply { isAccessible = true }
}
