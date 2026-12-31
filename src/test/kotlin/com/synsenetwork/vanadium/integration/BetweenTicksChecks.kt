package com.synsenetwork.vanadium.integration

import com.synsenetwork.vanadium.VanadiumServer
import java.util.concurrent.atomic.AtomicInteger
import net.minecraft.network.ConnectionProtocol
import net.minecraft.network.DisconnectionDetails
import net.minecraft.network.PacketListener
import net.minecraft.network.protocol.Packet
import net.minecraft.network.protocol.PacketFlow
import net.minecraft.network.protocol.PacketType
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.Level

/**
 * The time between two ticks: chunk tasks of all dimensions and what players wait for share it. When the next tick is
 * already due, chunk tasks and what players sent hold it up only for a moment.
 */
internal class BetweenTicksChecks private constructor(private val overworld: ServerLevel) {
    private val end = checkNotNull(overworld.server.getLevel(Level.END)) { "no End" }

    private fun schedule(checks: TickedChecks) {
        // The first of them may still have been part of the sprint.
        var ticks = 0
        checks.awaitAsync("between ticks: there is time between two ticks", 2) { ++ticks == 2 }
        scheduleShares(checks)
        scheduleLateTasks(checks)
        scheduleFlood(checks)
        checks.paced("between ticks: done") { println("BETWEEN_TICKS_CHECKS_PASSED") }
    }

    private fun scheduleShares(checks: TickedChecks) {
        var inOverworld = AtomicInteger()
        var inEnd = AtomicInteger()
        var forPlayers = 0
        var urgent = true
        checks.paced("between ticks: chunks load in two dimensions while somebody joins") {
            inOverworld = addTasks(overworld)
            inEnd = addTasks(end)
            VanadiumServer.instance()!!.spareTime().addUrgent {
                work()
                forPlayers++
                urgent
            }
        }
        checks.paced("between ticks: everybody got their share, and the tick did not wait for the rest") {
            urgent = false
            val shares = "overworld ${inOverworld.get()}, End ${inEnd.get()}, players $forPlayers"
            println("BETWEEN_TICKS_SHARES $shares")
            check(inOverworld.get() >= 3 && inEnd.get() >= 3 && forPlayers >= 3) { "somebody was left out: $shares" }
            check(inOverworld.get() + inEnd.get() < TASKS) { "the tick waited: $shares" }
        }
        checks.awaitAsync("between ticks: the rest", 200) { inOverworld.get() == TASKS && inEnd.get() == TASKS }
    }

    private fun scheduleLateTasks(checks: TickedChecks) {
        var done = AtomicInteger()
        checks.paced("between ticks: a tick takes too long while chunks load") {
            done = addTasks(overworld)
            Thread.sleep(120)
        }
        checks.paced("between ticks: the next one did not wait for them") {
            check(done.get() <= LATE_TASKS) { "the next tick, already due, waited for ${done.get()} chunk tasks" }
        }
        checks.awaitAsync("between ticks: the rest of them", 200) { done.get() == TASKS }
    }

    private fun scheduleFlood(checks: TickedChecks) {
        val handled = ArrayList<Int>()
        checks.paced("between ticks: players send more than can be handled before the next one") {
            repeat(TASKS) { overworld.server.packetProcessor().scheduleIfPossible(Sender, Slow(it, handled)) }
        }
        checks.paced("between ticks: it came anyway") {
            check(handled.size in 1..<TASKS) { "${handled.size} of $TASKS packets were handled before the next tick" }
        }
        checks.awaitAsync("between ticks: the rest of the packets", 200) { handled.size == TASKS }
        checks.paced("between ticks: they were handled in order") { check(handled == List(TASKS) { it }) { "out of order: $handled" } }
    }

    private object Sender : PacketListener {
        override fun flow() = PacketFlow.SERVERBOUND
        override fun protocol() = ConnectionProtocol.PLAY
        override fun isAcceptingMessages() = true
        override fun onDisconnect(details: DisconnectionDetails) = Unit
    }

    /** A packet that takes [TASK_NANOS] to handle. */
    private class Slow(private val index: Int, private val handled: MutableList<Int>) : Packet<Sender> {
        override fun type(): PacketType<out Packet<Sender>> = error("never sent")

        override fun handle(listener: Sender) {
            work()
            handled.add(index)
        }
    }

    /** How many of the level's new chunk tasks have run. */
    private fun addTasks(level: ServerLevel): AtomicInteger {
        val done = AtomicInteger()
        repeat(TASKS) {
            level.chunkSource.mainThreadProcessor.execute {
                work()
                done.incrementAndGet()
            }
        }
        return done
    }

    /** One tick of 50 ms with a wait after it. */
    private fun TickedChecks.paced(label: String, action: () -> Unit) = awaitAsync(label, 1) { action(); true }

    companion object {
        /** By the clock, so on a busy machine fewer tasks fit between two ticks, never more. */
        private const val TASK_NANOS = 1_000_000L

        /** Far more than fit between two ticks. */
        private const val TASKS = 400

        /** Vanadium's limit is 5 ms, and the last task may begin just before it is over. */
        private const val LATE_TASKS = 6

        fun schedule(overworld: ServerLevel, checks: TickedChecks) = BetweenTicksChecks(overworld).schedule(checks)

        private fun work() {
            val until = System.nanoTime() + TASK_NANOS
            while (System.nanoTime() < until) Thread.onSpinWait()
        }
    }
}
