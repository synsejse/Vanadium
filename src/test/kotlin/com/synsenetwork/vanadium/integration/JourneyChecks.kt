package com.synsenetwork.vanadium.integration

import com.mojang.authlib.GameProfile
import com.synsenetwork.vanadium.VanadiumServer
import com.synsenetwork.vanadium.chunk.TravellerAccess
import com.synsenetwork.vanadium.live.TestPlayer
import com.synsenetwork.vanadium.tick.Attempt
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents
import net.minecraft.core.BlockPos
import net.minecraft.network.protocol.game.ServerboundClientCommandPacket
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ClientInformation
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.util.ProblemReporter
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.EntityTypes
import net.minecraft.world.entity.animal.pig.Pig
import net.minecraft.world.entity.item.PrimedTnt
import net.minecraft.world.entity.projectile.arrow.Arrow
import net.minecraft.world.entity.projectile.throwableitemprojectile.ThrownEnderpearl
import net.minecraft.world.entity.vehicle.minecart.MinecartChest
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.Portal
import net.minecraft.world.level.block.RespawnAnchorBlock
import net.minecraft.world.level.portal.TeleportTransition
import net.minecraft.world.level.storage.LevelData
import net.minecraft.world.level.storage.TagValueOutput
import net.minecraft.world.phys.Vec3

/**
 * What can happen to those who wait for the other side of a portal ([Arrivals]): somebody moves them, hits them, saves them or
 * removes them, they leave the game, or the other side cannot be loaded. They may have entered it on the move, or on the way to what
 * they were about to hit. And to a player who waits for the place to respawn.
 */
internal class JourneyChecks private constructor(private val level: ServerLevel) {
    /** A portal whose other side is there, or cannot be loaded, once the test says so. */
    private class Gate(private val to: ServerLevel, private val place: Vec3) : Portal {
        val loaded = CompletableFuture<Unit>()
        var asked = 0
            private set

        override fun getPortalDestination(level: ServerLevel, entity: Entity, pos: BlockPos): TeleportTransition {
            asked++
            if (!loaded.isDone) throw Attempt.end { loaded }
            return TeleportTransition(to, place, Vec3.ZERO, 0f, 0f, TeleportTransition.DO_NOTHING)
        }
    }

    /** Fails to find a place to respawn while it is [lost]. */
    private class Player(server: MinecraftServer, level: ServerLevel, profile: GameProfile, information: ClientInformation) :
        ServerPlayer(server, level, profile, information) {
        var lost = false

        override fun findRespawnPositionAndUseSpawnBlock(consume: Boolean, then: TeleportTransition.PostTeleportTransition): TeleportTransition {
            if (lost) error("a test player has no place to respawn")
            return super.findRespawnPositionAndUseSpawnBlock(consume, then)
        }
    }

    private val nether = checkNotNull(level.server.getLevel(Level.NETHER)) { "no Nether" }
    private val ground = level.respawnData.pos().atY(240)
    private val floor = BlockPos.betweenClosed(ground.offset(-3, -1, -3), ground.offset(3, -1, 3))

    /** Where the pigs are. They still have to tick once both players are gone. */
    private val chunks = setOf(ChunkPos.containing(ground.west(4)), ChunkPos.containing(ground.east(4)))
    private val gate = Gate(nether, Vec3(8.5, 200.0, 8.5))
    private val broken = Gate(nether, Vec3.ZERO)
    private lateinit var rider: TestPlayer
    private lateinit var leaver: TestPlayer

    private fun schedule(checks: TickedChecks) {
        val pigs = ArrayList<Pig>()
        checks.then("journeys: two players and some pigs gather") {
            for (block in floor) level.setBlockAndUpdate(block, Blocks.STONE.defaultBlockState())
            for (chunk in chunks) level.setChunkForced(chunk.x(), chunk.z(), true)
            nether.setChunkForced(0, 0, true)
            for (block in BlockPos.betweenClosed(ANCHOR.offset(-1, -1, -1), ANCHOR.offset(1, -1, 1))) {
                nether.setBlock(block, Blocks.STONE.defaultBlockState(), 2)
            }
            nether.setBlock(ANCHOR, Blocks.RESPAWN_ANCHOR.defaultBlockState().setValue(RespawnAnchorBlock.CHARGE, 2), 2)
            rider = TestPlayer(level, "Rider", Vec3.atBottomCenterOf(ground.west(2)), create = ::Player)
            leaver = TestPlayer(level, "Leaver", Vec3.atBottomCenterOf(ground.east(2)))
            repeat(5) { pigs.add(floatingPig(ground.offset(2 * it - 4, 4, 0))) }
        }
        checks.awaitAsync("journeys: the players have loaded", 150) {
            rider.player.connection.hasClientLoaded() && leaver.player.connection.hasClientLoaded() && level.isPositionEntityTicking(ground)
        }
        schedulePortals(checks, pigs)
        scheduleMoving(checks)
        scheduleRespawn(checks)
        scheduleClient(checks)
        checks.then("journeys: clean up") {
            pigs.forEach { it.discard() }
            rider.close()
            for (block in floor) level.setBlockAndUpdate(block, Blocks.AIR.defaultBlockState())
            for (chunk in chunks) level.setChunkForced(chunk.x(), chunk.z(), false)
            nether.setChunkForced(0, 0, false)
            println("JOURNEY_CHECKS_PASSED")
        }
    }

    private fun schedulePortals(checks: TickedChecks, pigs: MutableList<Pig>) {
        val ticks = HashMap<Entity, Int>()
        lateinit var movedTo: Vec3
        checks.then("journeys: they set out, one player on a pig") {
            check(rider.player.startRiding(pigs[MOUNT], true, false)) { "the player cannot ride" }
            for (i in pigs.indices) pigs[i].setAsInsidePortal(if (i == TURNED_AWAY) broken else gate, pigs[i].blockPosition())
            leaver.player.setAsInsidePortal(gate, leaver.player.blockPosition())
        }
        checks.awaitAsync("journeys: the other side is not there for any of them", 40) { gate.asked == pigs.size && broken.asked == 1 }
        checks.then("journeys: all of them wait") {
            for (traveller in pigs + leaver.player) check(isTravelling(traveller)) { "$traveller does not wait" }
            for (traveller in pigs + rider.player) ticks[traveller] = traveller.tickCount
            check(savedCooldown(pigs[SAVED]) == 0) { "who is saved on the way must not enter a portal once they are loaded again" }
            for (hit in listOf(pigs[MOUNT], rider.player)) {
                check(!hit.hurtServer(level, level.damageSources().generic(), 1f)) { "$hit was hurt on the way" }
            }
            movedTo = pigs[MOVED].position().add(0.0, 2.0, 0.0)
            pigs[MOVED].setPos(movedTo)
            pigs[REMOVED].discard()
            leaver.close()
        }
        checks.then("journeys: the other side is there, or cannot be loaded") {
            for ((traveller, before) in ticks) check(traveller.tickCount == before) { "$traveller ticked on the way" }
            gate.loaded.complete(Unit)
            broken.loaded.completeExceptionally(IllegalStateException("a test's portal leads nowhere"))
        }
        checks.awaitAsync("journeys: nobody waits any more", 40) { pigs.none(::isTravelling) && !isTravelling(leaver.player) }
        checks.then("journeys: everybody is where they should be") {
            val saved = checkNotNull(nether.getEntity(pigs[SAVED].uuid)) { "the pig did not arrive" }
            check(saved.isOnPortalCooldown) { "the pig may go back at once" }
            val mount = checkNotNull(nether.getEntity(pigs[MOUNT].uuid)) { "the ridden pig did not arrive" }
            check(rider.player.level() === nether && rider.player.vehicle === mount) { "${rider.player} rides ${rider.player.vehicle}, not $mount" }
            check(pigs[MOVED].level() === level && pigs[MOVED].position() == movedTo) { "${pigs[MOVED]} left from where it had not entered" }
            check(!pigs[TURNED_AWAY].isRemoved && pigs[TURNED_AWAY].isOnPortalCooldown) { "${pigs[TURNED_AWAY]} is gone, or tries again at once" }
            for (gone in listOf(pigs[REMOVED], leaver.player)) {
                check(nether.getEntity(gone.uuid) == null && level.getEntity(gone.uuid) == null) { "$gone is back" }
            }
            check(level.server.playerList.getPlayer(leaver.player.uuid) == null) { "who left the game is back" }
            for (i in listOf(MOVED, TURNED_AWAY)) ticks[pigs[i]] = pigs[i].tickCount
            pigs[SAVED] = saved as Pig
            pigs[MOUNT] = mount as Pig
        }
        // Not necessarily in the next tick, which may be out of time.
        checks.awaitAsync("journeys: who stayed goes on", 20) { listOf(MOVED, TURNED_AWAY).all { pigs[it].tickCount > ticks.getValue(pigs[it]) } }
        checks.then("journeys: the rider gets off") { rider.player.stopRiding() }
    }

    /**
     * A minecart and lit TNT handle the portal first in their tick and move afterwards: they depart from where that tick leaves them.
     * A pearl and an arrow have left when they would hit something in the tick in which they enter.
     */
    private fun scheduleMoving(checks: TickedChecks) {
        val gates = List(4) { Gate(nether, Vec3(2.5 + 4 * it, 200.0, 2.5)) }
        lateinit var target: Pig
        lateinit var travellers: List<Entity>
        lateinit var entered: List<Vec3>
        checks.then("journeys: a minecart and TNT fall through portals, a pearl and an arrow fly into them") {
            target = floatingPig(ground.offset(0, 3, 2))
            val cart = MinecartChest(EntityTypes.CHEST_MINECART, level)
            cart.setItem(0, ItemStack(Items.STONE, 5))
            cart.setPos(Vec3.atBottomCenterOf(ground.offset(-3, 3, 2)))
            val tnt = PrimedTnt(level, ground.x - 1.5, ground.y + 3.0, ground.z + 2.5, null)
            val pearl = ThrownEnderpearl(level, target, ItemStack(Items.ENDER_PEARL))
            pearl.setPos(Vec3.atBottomCenterOf(ground.offset(2, 1, 2)))
            pearl.setDeltaMovement(0.0, -2.0, 0.0)
            val arrow = Arrow(level, target.x + 1.5, target.y + 0.4, target.z, ItemStack(Items.ARROW), null)
            arrow.setDeltaMovement(-2.0, 0.0, 0.0)
            travellers = listOf(cart, tnt, pearl, arrow)
            entered = travellers.map { it.position() }
            for ((traveller, gate) in travellers zip gates) {
                check(level.addFreshEntity(traveller)) { "$traveller was not added" }
                traveller.setAsInsidePortal(gate, traveller.blockPosition())
            }
        }
        checks.awaitAsync("journeys: the other side is not there for any of these", 40) { gates.all { it.asked == 1 } }
        checks.then("journeys: they wait where they have come to") {
            for ((traveller, from) in travellers zip entered) {
                check(isTravelling(traveller) && traveller.position() != from) { "$traveller does not wait, or still stands where it entered" }
            }
            gates.forEach { it.loaded.complete(Unit) }
        }
        checks.awaitAsync("journeys: these have left", 40) { travellers.none(::isTravelling) }
        checks.then("journeys: they have arrived without hitting anything") {
            val arrived = travellers.map { checkNotNull(nether.getEntity(it.uuid)) { "$it did not arrive" } }
            check(target.position() == Vec3.atBottomCenterOf(ground.offset(0, 3, 2))) { "the pearl took its owner to ${target.position()}" }
            check(target.health == target.maxHealth) { "the arrow hit $target" }
            val load = arrived.filterIsInstance<MinecartChest>().single().removeItemNoUpdate(0)
            check(load.count == 5) { "the minecart arrived with $load" }
            arrived.forEach { it.discard() }
            target.discard()
        }
    }

    /** The search looks at the anchor without using it. Then the respawn takes one charge. */
    private fun scheduleRespawn(checks: TickedChecks) {
        val anchor = ChunkPos.containing(ANCHOR)
        lateinit var dead: Player
        checks.awaitAsync("journeys: the respawn anchor's chunk is unloaded", 300) { nether.chunkSource.getChunkNow(anchor.x(), anchor.z()) == null }
        checks.then("journeys: a player dies, and there is no place to respawn") {
            dead = rider.player as Player
            dead.setRespawnPosition(ServerPlayer.RespawnConfig(LevelData.RespawnData.of(Level.NETHER, ANCHOR, 0f, 0f), false), false)
            dead.lost = true
            dead.kill(dead.level())
            check(dead.isDeadOrDying) { "they live" }
            respawn()
        }
        checks.awaitAsync("journeys: they stay on the death screen, and leave the level", 60) { dead.isRemoved }
        checks.then("journeys: they are still dead, and try again") {
            check(rider.player === dead && dead.isDeadOrDying) { "they are back" }
            check(dead !in nether.players()) { "$dead is still a player of $nether" }
            dead.lost = false
            respawn()
        }
        checks.awaitAsync("journeys: they respawn", 400) { rider.player !== dead }
        checks.then("journeys: they stand at the anchor, which has lost one charge") {
            val at = rider.player.blockPosition()
            check(rider.player.level() === nether && at.distManhattan(ANCHOR) <= 3) { "they are at $at in ${rider.player.level()}" }
            val charge = nether.getBlockState(ANCHOR).getValue(RespawnAnchorBlock.CHARGE)
            check(charge == 1) { "of two charges, $charge are left" }
        }
    }

    /** An integrated server's client changes blocks of its own level, also while the server thread searches. */
    private fun scheduleClient(checks: TickedChecks) {
        val arrivals = VanadiumServer.instance()!!.arrivals()
        val undisturbed = ArrayList<Boolean>()
        val changeElsewhere = {
            val change = CompletableFuture.runAsync { arrivals.beforeChange() }
            val failed = change.handle { _, failure -> failure != null }.get(10, TimeUnit.SECONDS)
            undisturbed.add(!failed && arrivals.isSearching)
        }
        checks.then("journeys: another thread changes a block during a search, and while one is prepared") {
            arrivals.search(changeElsewhere, {}, { throw it })
            arrivals.prepare(changeElsewhere)
        }
        checks.awaitAsync("journeys: both have ended", 40) { undisturbed.size == 2 }
        checks.then("journeys: that thread's change was none of theirs") {
            check(undisturbed.all { it }) { "undisturbed: $undisturbed" }
        }
    }

    private fun respawn() = rider.send(ServerboundClientCommandPacket(ServerboundClientCommandPacket.Action.PERFORM_RESPAWN))

    private fun floatingPig(pos: BlockPos): Pig {
        val pig = Pig(EntityTypes.PIG, level)
        pig.isNoAi = true
        pig.isNoGravity = true
        pig.setPos(Vec3.atBottomCenterOf(pos))
        check(level.addFreshEntity(pig)) { "the pig was not added" }
        return pig
    }

    private fun savedCooldown(entity: Entity): Int {
        val output = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, level.registryAccess())
        entity.saveWithoutId(output)
        return output.buildResult().getIntOr("PortalCooldown", -1)
    }

    private fun isTravelling(entity: Entity): Boolean = (entity as TravellerAccess).`vanadium$isTravelling`()

    companion object {
        /** The pigs, by what happens to them. */
        private const val SAVED = 0
        private const val MOVED = 1
        private const val REMOVED = 2
        private const val TURNED_AWAY = 3
        private const val MOUNT = 4

        private val ANCHOR = BlockPos(40_008, 200, 40_008)

        fun schedule(level: ServerLevel, checks: TickedChecks) = JourneyChecks(level).schedule(checks)

        /** Starts a search that needs one more chunk whenever one has come. It must not keep the server from stopping. */
        fun searchUntilStopped(level: ServerLevel) {
            var steps = 0
            val find = { level.getBlockState(BlockPos(60_008 + 16 * steps++, 200, 60_008)) }
            VanadiumServer.instance()!!.arrivals().search(find, { error("the search has ended") }, { throw it })
            ServerLifecycleEvents.SERVER_STOPPED.register {
                check(steps > 0) { "the search has not begun" }
                println("JOURNEY_SEARCH_LEFT steps=$steps")
            }
        }
    }
}
