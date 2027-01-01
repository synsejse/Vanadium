package com.synsenetwork.vanadium.integration

import com.synsenetwork.vanadium.chunk.TravellerAccess
import com.synsenetwork.vanadium.live.TestPlayer
import com.synsenetwork.vanadium.live.runCommand
import net.minecraft.core.BlockPos
import net.minecraft.network.protocol.game.ClientboundGameEventPacket
import net.minecraft.network.protocol.game.ServerboundClientCommandPacket
import net.minecraft.network.protocol.game.ServerboundPlayerLoadedPacket
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.server.level.TicketType
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.EntitySpawnReason
import net.minecraft.world.entity.EntityTypes
import net.minecraft.world.entity.ai.village.poi.PoiManager
import net.minecraft.world.entity.ai.village.poi.PoiTypes
import net.minecraft.world.entity.animal.pig.Pig
import net.minecraft.world.entity.item.FallingBlockEntity
import net.minecraft.world.entity.item.ItemEntity
import net.minecraft.world.item.Items
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.storage.LevelData
import net.minecraft.world.phys.AABB
import net.minecraft.world.phys.Vec3

/**
 * Who goes through a portal or respawns waits alone for the chunks on the other side: the tick that starts the journey ends
 * without them, and until the traveller has arrived they neither tick nor get hurt.
 */
internal class ArrivalChecks private constructor(private val level: ServerLevel) {
    private val end = checkNotNull(level.server.getLevel(Level.END)) { "no End" }
    private val nether = checkNotNull(level.server.getLevel(Level.NETHER)) { "no Nether" }
    private val portal = level.respawnData.pos().atY(230)
    private lateinit var client: TestPlayer
    private lateinit var before: ServerPlayer
    private lateinit var pig: Pig
    private val pair = ArrayList<Pig>()
    private var ticks = 0

    private fun schedule(checks: TickedChecks) {
        checks.then("arrivals: a player joins") {
            for (x in -2..2) for (z in -2..2) level.setBlockAndUpdate(portal.offset(x, -1, z), Blocks.STONE.defaultBlockState())
            client = TestPlayer(level, "Wanderer", Vec3.atBottomCenterOf(portal))
        }
        checks.awaitAsync("arrivals: their client has loaded", 100) { client.player.connection.hasClientLoaded() }
        schedulePair(checks)
        scheduleEndPortal(checks)
        scheduleCredits(checks)
        scheduleRespawn(checks)
        scheduleWait(checks)
        scheduleFallingBlock(checks)
        scheduleGateway(checks)
        checks.then("arrivals: clean up") {
            pig.discard()
            client.close()
            for (x in -2..2) for (z in -2..2) level.setBlockAndUpdate(portal.offset(x, -1, z), Blocks.AIR.defaultBlockState())
            println("ARRIVAL_CHECKS_PASSED")
        }
    }

    /** Neither finds a portal in the Nether when it leaves, but the second to arrive uses what the first has built. */
    private fun schedulePair(checks: TickedChecks) {
        checks.then("arrivals: two pigs enter a new Nether portal together") {
            level.setBlock(portal.north(2), Blocks.NETHER_PORTAL.defaultBlockState(), 2 or 16)
            repeat(2) { pair.add(floatingPig(level, portal.north(2))) }
        }
        checks.awaitAsync("arrivals: they reach the Nether", 400) { pair.all { nether.getEntity(it.uuid) != null } }
        checks.then("arrivals: they came out of the same portal") {
            val exit = checkNotNull(nether.getEntity(pair[0].uuid)).blockPosition()
            val blocks = nether.poiManager.getInSquare({ it.`is`(PoiTypes.NETHER_PORTAL) }, exit, 48, PoiManager.Occupancy.ANY).count()
            check(blocks == 6L) { "$blocks portal blocks around $exit" }
            for (pig in pair) checkNotNull(nether.getEntity(pig.uuid)).discard()
            level.setBlock(portal.north(2), Blocks.AIR.defaultBlockState(), 2)
        }
    }

    private fun floatingPig(level: ServerLevel, pos: BlockPos): Pig {
        val pig = checkNotNull(EntityTypes.PIG.create(level, EntitySpawnReason.COMMAND)) { "no pig" }
        pig.isNoGravity = true
        pig.setPos(Vec3.atBottomCenterOf(pos))
        check(level.addFreshEntity(pig)) { "the pig was not added" }
        return pig
    }

    private fun scheduleEndPortal(checks: TickedChecks) {
        checks.then("arrivals: they stand in an End portal") {
            check(!isThere(end, ServerLevel.END_SPAWN_POINT)) { "the other side is already loaded" }
            level.setBlock(portal, Blocks.END_PORTAL.defaultBlockState(), 2)
        }
        var waited = 0
        checks.awaitAsync("arrivals: they reach the End", 400) {
            val player = client.player
            if (player.level() === end) {
                check(isThere(end, player.blockPosition())) { "they arrived before the End did" }
                check(waited > 0) { "nobody saw them wait" }
                return@awaitAsync true
            }
            if (!isTravelling(player)) return@awaitAsync false
            if (waited++ == 0) {
                check(!isThere(end, ServerLevel.END_SPAWN_POINT)) { "the tick waited for the End" }
                ticks = player.tickCount
            }
            check(player.tickCount == ticks) { "they ticked on their way" }
            check(!player.hurtServer(level, level.damageSources().generic(), 1f)) { "they were hurt on their way" }
            false
        }
        checks.then("arrivals: the portal goes") { level.setBlock(portal, Blocks.AIR.defaultBlockState(), 2) }
    }

    private fun scheduleCredits(checks: TickedChecks) {
        // It begins with the arrival, and standing in a portal renews it.
        checks.awaitAsync("arrivals: they may use a portal again", 40) { !client.player.isOnPortalCooldown }
        checks.then("arrivals: they leave the End") {
            check(client.player.level() === end) { "the portal sent them back" }
            before = client.player
            client.packets.clear()
            end.setBlock(before.blockPosition(), Blocks.END_PORTAL.defaultBlockState(), 2)
        }
        checks.awaitAsync("arrivals: they see the credits", 40) {
            client.packets.any { it is ClientboundGameEventPacket && it.event == ClientboundGameEventPacket.WIN_GAME }
        }
        checks.then("arrivals: they have seen enough") {
            check(before.isRemoved && before.wonGame) { "they are still in the End" }
            respawn()
        }
        awaitRespawn(checks, "at the world's spawn") {
            check(client.player.level() === level) { "they respawned in ${client.player.level()}" }
        }
    }

    private fun scheduleRespawn(checks: TickedChecks) {
        checks.then("arrivals: they die, and will respawn where nobody has been") {
            check(!isThere(level, FAR)) { "the terrain at $FAR exists" }
            before = client.player
            before.setRespawnPosition(ServerPlayer.RespawnConfig(LevelData.RespawnData.of(Level.OVERWORLD, FAR, 0f, 0f), true), false)
            before.kill(level)
            check(before.isDeadOrDying) { "they live" }
            respawn()
        }
        checks.then("arrivals: the tick did not wait for the terrain") {
            check(client.player === before && !isThere(level, FAR)) { "they respawned at once" }
            // An impatient player clicks again.
            respawn()
        }
        awaitRespawn(checks, "in the new terrain") {
            check(client.player.blockPosition() == FAR && isThere(level, FAR)) { "they respawned at ${client.player.position()}" }
        }
    }

    private fun respawn() = client.send(ServerboundClientCommandPacket(ServerboundClientCommandPacket.Action.PERFORM_RESPAWN))

    private fun awaitRespawn(checks: TickedChecks, where: String, verify: () -> Unit) {
        checks.awaitAsync("arrivals: they respawn $where", 400) { client.player !== before }
        checks.then("arrivals: they are alive $where") {
            check(client.player.isAlive && level.server.playerList.getPlayer(client.player.uuid) === client.player) { "they are not back" }
            verify()
            client.send(ServerboundPlayerLoadedPacket())
        }
    }

    /** Who has to wait in a portal finds the other side loaded when it takes them. */
    private fun scheduleWait(checks: TickedChecks) {
        val exit = ChunkPos.containing(BlockPos.containing(FAR.x / 8.0, 0.0, FAR.z / 8.0))
        checks.then("arrivals: they wait in a Nether portal") {
            check(!isThere(nether, exit.worldPosition)) { "the other side is already loaded" }
            level.server.runCommand("gamerule players_nether_portal_default_delay 100000")
            level.setBlock(FAR, Blocks.NETHER_PORTAL.defaultBlockState(), 2 or 16)
        }
        checks.awaitAsync("arrivals: the other side is loaded for them", 600) {
            check(client.player.level() === level && !isTravelling(client.player)) { "they have left" }
            ChunkPos.rangeClosed(exit, 2).allMatch { isThere(nether, it.worldPosition) }
        }
        checks.then("arrivals: the portal takes them") {
            check(nether.poiManager.getInSquare({ it.`is`(PoiTypes.NETHER_PORTAL) }, exit.worldPosition, 48, PoiManager.Occupancy.ANY).count() == 0L) {
                "the preparation has built a portal"
            }
            level.server.runCommand("gamerule players_nether_portal_default_delay 0")
        }
        var waited = 0
        checks.awaitAsync("arrivals: they are in the Nether", 40) {
            if (isTravelling(client.player)) waited++
            client.player.level() === nether
        }
        checks.then("arrivals: they arrived at once") {
            check(waited <= 1) { "they waited $waited ticks" }
            level.server.runCommand("gamerule players_nether_portal_default_delay 80")
        }
    }

    /** Vanilla makes two blocks of one, and keeps it that way on purpose. */
    private fun scheduleFallingBlock(checks: TickedChecks) {
        checks.then("arrivals: sand falls into an End portal and lands there") {
            // The player is far away now.
            level.chunkSource.addTicketWithRadius(TicketType.PORTAL, ChunkPos.containing(portal), 3)
            level.setBlock(portal, Blocks.END_PORTAL.defaultBlockState(), 2)
            // Fast enough to touch the portal and the ground below it in the same tick.
            FallingBlockEntity.fall(level, portal.above(), Blocks.SAND.defaultBlockState()).setDeltaMovement(0.0, -2.0, 0.0)
        }
        checks.awaitAsync("arrivals: it lands in the End, as a block and as an item", 100) {
            // The ground there is the platform's.
            val landing = ServerLevel.END_SPAWN_POINT.below()
            val items = if (isThere(end, landing)) end.getEntitiesOfClass(ItemEntity::class.java, AABB(landing).inflate(4.0)) else emptyList()
            items.any { it.item.`is`(Items.SAND) } && end.getBlockState(landing).`is`(Blocks.SAND)
        }
        checks.then("arrivals: the portal goes again") { level.setBlock(portal, Blocks.AIR.defaultBlockState(), 2) }
    }

    /** The first use of a gateway looks for a place far out, in chunks that do not exist yet, and builds the exit there. */
    private fun scheduleGateway(checks: TickedChecks) {
        checks.then("arrivals: a pig enters a new gateway") {
            end.setBlockAndUpdate(GATEWAY, Blocks.END_GATEWAY.defaultBlockState())
            pig = floatingPig(end, GATEWAY)
        }
        var waited = 0
        checks.awaitAsync("arrivals: the pig comes out far away", 600) {
            if (isTravelling(pig)) {
                if (waited++ == 0) ticks = pig.tickCount
                check(pig.tickCount == ticks) { "the pig ticked on its way" }
                return@awaitAsync false
            }
            pig.x > OUTER_ISLANDS
        }
        checks.then("arrivals: the server did not wait with the pig") { check(waited > 1) { "it arrived after $waited ticks" } }
    }

    private fun isTravelling(entity: Entity): Boolean = (entity as TravellerAccess).`vanadium$isTravelling`()

    private fun isThere(level: ServerLevel, pos: BlockPos): Boolean = level.chunkSource.getChunkNow(pos.x shr 4, pos.z shr 4) != null

    companion object {
        private val FAR = BlockPos(-80_008, 200, 80_008)
        private val GATEWAY = ServerLevel.END_SPAWN_POINT.offset(5, 5, 0)
        private const val OUTER_ISLANDS = 500.0

        fun schedule(level: ServerLevel, checks: TickedChecks) = ArrivalChecks(level).schedule(checks)
    }
}
