package com.synsenetwork.vanadium.integration

import com.mojang.authlib.GameProfile
import com.synsenetwork.vanadium.live.TestPlayer
import net.minecraft.core.BlockPos
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket
import net.minecraft.network.protocol.ping.ClientboundPongResponsePacket
import net.minecraft.network.protocol.ping.ServerboundPingRequestPacket
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ClientInformation
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.GameType
import net.minecraft.world.phys.Vec3

/**
 * A player in terrain that does not exist yet waits for it alone: the tick they arrive in neither waits for the chunk nor ticks
 * them, and what they do meanwhile happens once it is there.
 */
internal class HeldInputChecks private constructor(private val level: ServerLevel) {
    private class Player(server: MinecraftServer, level: ServerLevel, profile: GameProfile, information: ClientInformation) :
        ServerPlayer(server, level, profile, information) {
        var ticks = 0

        override fun doTick() {
            ticks++
            super.doTick()
        }
    }

    private lateinit var client: TestPlayer
    private val player get() = client.player as Player
    private var position = Vec3.ZERO
    private var placed = 0L

    private fun schedule(checks: TickedChecks) {
        checks.then("held input: a player joins") {
            client = TestPlayer(level, "Traveller", Vec3.atBottomCenterOf(level.respawnData.pos().atY(200)), create = ::Player)
            player.setGameMode(GameType.CREATIVE)
        }
        checks.awaitAsync("held input: their client has loaded", 100) { player.connection.hasClientLoaded() && player.ticks > 0 }
        scheduleArrival(checks)
        scheduleFlight(checks)
        checks.then("held input: clean up") { client.close() }
    }

    private fun scheduleArrival(checks: TickedChecks) {
        var ticks = 0
        checks.then("held input: they teleport to terrain that does not exist") {
            position = ARRIVAL
            check(!isThere(position)) { "the terrain at $position exists" }
            player.teleportTo(position.x, position.y, position.z)
            ticks = player.ticks
            move(STEP)
            client.packets.clear()
            client.send(ServerboundPingRequestPacket(0))
        }
        var waited = 0
        checks.awaitAsync("held input: they are there once it exists", 200) {
            // At the end of the first tick only a server that waited for the chunk would have it.
            if (waited++ == 0) {
                check(!isThere(position)) { "the tick waited for the terrain" }
                check(client.packets.any { it is ClientboundPongResponsePacket }) { "their ping waited with them" }
            }
            if (player.ticks == ticks) {
                check(player.position() == ARRIVAL) { "they moved to ${player.position()} without terrain" }
                move(STEP)
                return@awaitAsync false
            }
            check(isThere(position)) { "they ticked without terrain" }
            true
        }
        checks.awaitAsync("held input: every step they took counts", 5) { player.position() == position }
        checks.then("held input: none was refused") {
            // The client is placed once by the teleport.
            placed = client.placed
            println("HELD_INPUT_CHECKS_PASSED waited=$waited steps=${((position.x - ARRIVAL.x) / STEP).toInt()}")
        }
    }

    /** Faster than the terrain is made. */
    private fun scheduleFlight(checks: TickedChecks) {
        var steps = 0
        checks.awaitAsync("held input: they fly on into the unknown", FLIGHT_TICKS + 5) {
            move(FLIGHT_STEP)
            ++steps == FLIGHT_TICKS
        }
        checks.awaitAsync("held input: they get where their client is", 400) { player.position() == position }
        checks.then("held input: no part of the flight was refused") {
            check(client.placed == placed) { "the server put them back ${client.placed - placed} times" }
        }
    }

    private fun move(distance: Double) {
        position = position.add(distance, 0.0, 0.0)
        client.send(ServerboundMovePlayerPacket.Pos(position, false, false))
    }

    private fun isThere(position: Vec3): Boolean {
        val chunk = ChunkPos.containing(BlockPos.containing(position))
        return level.chunkSource.getChunkNow(chunk.x(), chunk.z()) != null
    }

    companion object {
        private val ARRIVAL = Vec3(70_008.5, 250.0, -70_007.5)
        private const val STEP = 0.5
        private const val FLIGHT_STEP = 6.0
        private const val FLIGHT_TICKS = 30

        fun schedule(level: ServerLevel, checks: TickedChecks) = HeldInputChecks(level).schedule(checks)
    }
}
