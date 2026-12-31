package com.synsenetwork.vanadium.integration

import com.synsenetwork.vanadium.live.BotClient
import com.synsenetwork.vanadium.live.BotTraffic
import com.synsenetwork.vanadium.live.ClientProtocol
import com.synsenetwork.vanadium.live.WindowCounters
import io.netty.channel.MultiThreadIoEventLoopGroup
import io.netty.channel.nio.NioIoHandler
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import net.minecraft.server.MinecraftServer
import net.minecraft.server.dedicated.DedicatedServer
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.phys.Vec3

/**
 * Clients that connect at the same moment over TCP log in, get their chunks, play and leave, as real ones do. Then the server
 * pauses because it is empty, and the next client wakes it.
 */
internal class LoginChecks private constructor(private val server: MinecraftServer) {
    private val group = MultiThreadIoEventLoopGroup(1, Thread.ofPlatform().daemon().name(WindowCounters.CLIENT_THREADS, 0).factory(),
        NioIoHandler.newFactory())
    private val traffic = BotTraffic()
    private val protocol = ClientProtocol(server.registryAccess())
    private val bots = List(CLIENTS) { BotClient(it, protocol, traffic, 8.0, InetSocketAddress("127.0.0.1", server.port)) }

    private fun schedule(checks: TickedChecks) {
        val began = HashMap<BotClient, Vec3>()
        var confirmed = 0
        checks.then("login: $CLIENTS clients connect at once") { bots.forEach { it.connect(group) } }
        checks.awaitAsync("login: all of them are in the game", 200) { bots.all { player(it)?.connection?.hasClientLoaded() == true } }
        checks.then("login: they begin to walk") { bots.associateWithTo(began) { inGame(it).position() } }
        checks.awaitAsync("login: they get somewhere, and the server confirms what they touch", 100) {
            confirmed += traffic.take().getValue("block_ack_count").toInt()
            confirmed >= CLIENTS && bots.all { inGame(it).position().distanceTo(began.getValue(it)) > 1 }
        }
        checks.then("login: they leave") { bots.forEach { it.disconnect() } }
        checks.awaitAsync("login: the server lets them go", 100) { bots.none { it.name in server.playerNames } }
        schedulePause(checks)
        checks.then("login: done") {
            group.shutdownGracefully()
            println("LOGIN_CHECKS_PASSED clients=$CLIENTS confirmed=$confirmed")
        }
    }

    private fun schedulePause(checks: TickedChecks) {
        val dedicated = server as DedicatedServer
        val visitor = BotClient(CLIENTS, protocol, traffic, 8.0, InetSocketAddress("127.0.0.1", server.port))
        val paused = AtomicInteger()
        checks.then("login: the empty server may pause") {
            check(server.playerCount == 0) { "still here: ${server.playerNames.toList()}" }
            dedicated.setPauseWhenEmptySeconds(1)
            // No step runs while it is paused.
            thread(isDaemon = true) {
                while (EMPTY_TICKS.getInt(server) < 2 * TICKS_PER_SECOND) Thread.sleep(10)
                paused.set(server.tickCount)
                visitor.connect(group)
            }
        }
        checks.awaitAsync("login: a client wakes the paused server", 200) { player(visitor)?.connection?.hasClientLoaded() == true }
        checks.then("login: they leave as well") {
            check(paused.get() > 0) { "the server did not pause" }
            dedicated.setPauseWhenEmptySeconds(60)
            visitor.disconnect()
        }
        checks.awaitAsync("login: the server is empty again", 100) { server.playerCount == 0 }
    }

    private fun player(bot: BotClient): ServerPlayer? {
        check(bot.failure == null) { "${bot.name}: ${bot.failure}" }
        return server.playerList.getPlayerByName(bot.name)
    }

    private fun inGame(bot: BotClient): ServerPlayer = checkNotNull(player(bot)) { "${bot.name} left" }

    companion object {
        private const val CLIENTS = 3
        private const val TICKS_PER_SECOND = 20
        private val EMPTY_TICKS = MinecraftServer::class.java.getDeclaredField("emptyTicks").apply { isAccessible = true }

        fun schedule(server: MinecraftServer, checks: TickedChecks) = LoginChecks(server).schedule(checks)
    }
}
