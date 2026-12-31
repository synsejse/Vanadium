package com.synsenetwork.vanadium.integration

import com.mojang.authlib.GameProfile
import com.synsenetwork.vanadium.concurrent.Interactions
import com.synsenetwork.vanadium.live.TestPlayer
import com.synsenetwork.vanadium.tick.CurrentWave
import java.util.SplittableRandom
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.core.SectionPos
import net.minecraft.network.chat.Component
import net.minecraft.network.protocol.Packet
import net.minecraft.network.protocol.game.ClientboundBlockChangedAckPacket
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ClientInformation
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.stats.Stats
import net.minecraft.world.effect.MobEffectInstance
import net.minecraft.world.effect.MobEffects
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.ExperienceOrb
import net.minecraft.world.entity.decoration.ArmorStand
import net.minecraft.world.entity.item.ItemEntity
import net.minecraft.world.item.DyeColor
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.GameType
import net.minecraft.world.level.block.BedBlock
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.entity.ChestBlockEntity
import net.minecraft.world.phys.AABB
import net.minecraft.world.phys.Vec3

/**
 * Players tick in the entity wave, once per tick: several who stand on one spot share out what lies there without losing or
 * doubling any of it, leave a chest and a bed they shared as they found them, follow a camera, and can fail or be kicked there.
 */
internal class PlayerTickChecks private constructor(private val level: ServerLevel) {
    /** Counts its ticks, and runs [next] in one of them. */
    private class Player(server: MinecraftServer, level: ServerLevel, profile: GameProfile, information: ClientInformation) :
        ServerPlayer(server, level, profile, information) {
        var ticks = 0
        var outsideWave = 0
        var next: (() -> Unit)? = null
        var actedAt = 0L

        /** Whether the chunks around it changed while other entities ticked. */
        var movedInWave = false

        override fun setLastSectionPos(position: SectionPos) {
            if (CurrentWave.isWorkerThread() || CurrentWave.isParallelWaveCaller()) movedInWave = true
            super.setLastSectionPos(position)
        }

        override fun resetLastActionTime() {
            actedAt = System.nanoTime()
            super.resetLastActionTime()
        }

        override fun doTick() {
            ticks++
            if (!Interactions.active) outsideWave++
            super.doTick()
            val action = next
            next = null
            action?.invoke()
        }
    }

    private val random = SplittableRandom(28)
    private val spot = Vec3.atBottomCenterOf(level.respawnData.pos().atY(200))
    private val chunk = ChunkPos.containing(BlockPos.containing(spot))
    /** Without a floor they are kicked for flying. */
    private val floor = BlockPos.containing(spot).below().let { BlockPos.betweenClosed(it.offset(-3, 0, -3), it.offset(3, 0, 3)) }
    private val clients = ArrayList<TestPlayer>()
    private val players get() = clients.map { it.player as Player }
    private val unprotected = Interactions.timeouts + Interactions.cycles
    private val lying = ArrayList<Entity>()
    private var dropped = 0
    private var experience = 0

    private fun schedule(checks: TickedChecks) {
        checks.then("player ticks: players gather on one spot") {
            // The chunk would unload under them once if the last players around have just left.
            level.setChunkForced(chunk.x(), chunk.z(), true)
            check(level.noCollision(AABB.ofSize(spot, 4.0, 4.0, 4.0))) { "$spot is not free" }
            for (block in floor) level.setBlockAndUpdate(block, Blocks.STONE.defaultBlockState())
            repeat(PLAYERS) { clients.add(TestPlayer(level, "Ticker$it", spot, recording = false, create = ::Player)) }
            for (player in players) player.setGameMode(GameType.SURVIVAL)
        }
        checks.awaitAsync("player ticks: their clients have loaded", 150) {
            players.all { it.connection.hasClientLoaded() } && level.isPositionEntityTicking(BlockPos.containing(spot))
        }
        scheduleOnce(checks)
        schedulePickups(checks)
        scheduleSharedBlocks(checks)
        scheduleOmens(checks)
        scheduleInput(checks)
        scheduleCamera(checks)
        scheduleLeaving(checks)
        checks.then("player ticks: clean up") {
            check(Interactions.timeouts + Interactions.cycles == unprotected) { "a player's tick wrote unprotected" }
            clients.forEach { it.close() }
            for (block in floor) level.setBlockAndUpdate(block, Blocks.AIR.defaultBlockState())
            level.setChunkForced(chunk.x(), chunk.z(), false)
            println("PLAYER_TICK_CHECKS_PASSED players=$PLAYERS items=$dropped experience=$experience")
        }
    }

    private fun scheduleOnce(checks: TickedChecks) {
        val played = Stats.CUSTOM.get(Stats.PLAY_TIME)
        fun count() = players.map { it.ticks to it.getStats().getValue(played) }
        var before = count()
        var seen = 0
        checks.until("player ticks: each player ticks once per tick, in the wave") {
            val now = count()
            if (seen > 0) check(now == before.map { (ticks, time) -> ticks + 1 to time + 1 }) { "ticks and play time went from $before to $now" }
            before = now
            players.forEach { it.outsideWave = 0 }
            ++seen == 10
        }
        checks.then("player ticks: none of them outside the wave") { check(players.all { it.outsideWave == 0 }) }
    }

    private fun schedulePickups(checks: TickedChecks) {
        var rounds = 0
        checks.until("player ticks: they pick up items and experience together") {
            repeat(ITEMS) {
                val count = random.nextInt(1, 9)
                dropped += count
                drop(ItemEntity(level, spot.x, spot.y + 0.5, spot.z, ItemStack(Items.STONE, count), 0.0, 0.0, 0.0).apply { setNoPickUpDelay() })
            }
            repeat(ORBS) {
                experience += 3
                drop(ExperienceOrb(level, spot.x, spot.y + 0.5, spot.z, 3))
            }
            ++rounds == ROUNDS
        }
        var waited = 0
        checks.until("player ticks: nothing is left to pick up") {
            val left = lying.filter { !it.isRemoved }
            check(++waited < 200) { "${left.size} are left, such as ${left.first()} moving ${left.first().deltaMovement}" }
            left.isEmpty()
        }
        checks.then("player ticks: every item and point was picked up once") {
            val items = players.sumOf { it.inventory.countItem(Items.STONE) }
            check(items == dropped) { "the players have $items of $dropped items" }
            val points = players.sumOf { it.totalExperience }
            check(points == experience) { "the players have $points of $experience experience points" }
            check(players.count { it.inventory.countItem(Items.STONE) > 0 } > 1) { "one player got everything" }
            val counted = players.sumOf { it.getStats().getValue(Stats.ITEM_PICKED_UP.get(Items.STONE)) }
            check(counted == dropped) { "their statistics count $counted of $dropped items" }
        }
    }

    private fun drop(entity: Entity) {
        entity.deltaMovement = Vec3.ZERO
        check(level.addFreshEntity(entity)) { "could not add $entity" }
        lying.add(entity)
    }

    private fun scheduleSharedBlocks(checks: TickedChecks) {
        val chest = BlockPos.containing(spot).east()
        val bed = BlockPos.containing(spot).west()
        checks.then("player ticks: all open one chest") {
            level.setBlockAndUpdate(chest, Blocks.CHEST.defaultBlockState())
            for (player in players) player.openMenu(level.getBlockEntity(chest) as ChestBlockEntity)
            check(ChestBlockEntity.getOpenCount(level, chest) == PLAYERS) { "${ChestBlockEntity.getOpenCount(level, chest)} of $PLAYERS opened it" }
            for (player in players) player.teleportTo(spot.x + 20, spot.y, spot.z)
        }
        checks.then("player ticks: too far from it, all have closed it") {
            check(players.all { it.containerMenu === it.inventoryMenu }) { "a menu stayed open" }
            check(ChestBlockEntity.getOpenCount(level, chest) == 0) { "the chest counts ${ChestBlockEntity.getOpenCount(level, chest)} viewers" }
            level.setBlockAndUpdate(bed, Blocks.BED.pick(DyeColor.RED).defaultBlockState())
            for (player in players) player.startSleeping(bed)
            check(level.getBlockState(bed).getValue(BedBlock.OCCUPIED)) { "nobody sleeps in the bed" }
        }
        checks.then("player ticks: by day, all have got up") {
            check(players.none { it.isSleeping }) { "a player still sleeps" }
            check(!level.getBlockState(bed).getValue(BedBlock.OCCUPIED)) { "the empty bed is taken" }
            for (block in listOf(chest, bed)) level.setBlockAndUpdate(block, Blocks.AIR.defaultBlockState())
        }
    }

    /** The raid begins once the wave is over. It takes its level from the omens, which have ended by then. */
    private fun scheduleOmens(checks: TickedChecks) {
        val village = BlockPos.containing(spot)
        val amplifiers = listOf(0, 1)
        checks.then("player ticks: two players bring their omens to one village") {
            check(level.getRaidAt(village) == null) { "there is a raid already" }
            for ((player, amplifier) in players.zip(amplifiers)) {
                player.setRaidOmenPosition(village)
                player.addEffect(MobEffectInstance(MobEffects.RAID_OMEN, 1, amplifier))
            }
        }
        checks.then("player ticks: one raid begins with the level of both") {
            val raid = checkNotNull(level.getRaidAt(village)) { "there is no raid" }
            check(raid.raidOmenLevel == amplifiers.sumOf { it + 1 }) { "the raid has level ${raid.raidOmenLevel}" }
            check(players.none { it.hasEffect(MobEffects.RAID_OMEN) }) { "an omen has not ended" }
            raid.stop()
        }
    }

    /** What arrives while the server waits is answered then; vanilla answers in the connection's part of the next tick. */
    private fun scheduleInput(checks: TickedChecks) {
        val block = BlockPos.containing(spot).north(2)
        lateinit var builder: TestPlayer
        checks.then("player input: a builder joins") {
            builder = TestPlayer(level, "Builder", spot, create = ::Player)
            builder.player.setGameMode(GameType.CREATIVE)
        }
        checks.awaitAsync("player input: the builder has the chunk", 100) {
            builder.player.connection.hasClientLoaded() &&
                builder.packets.any { it is ClientboundLevelChunkWithLightPacket && it.x == chunk.x() && it.z == chunk.z() }
        }
        var sequence = 0
        var received = emptyList<Packet<*>>()
        var beforeTick = 0L
        checks.awaitAsync("player input: a broken block is answered long before the next tick", 40) {
            val player = builder.player as Player
            if (sequence > 0) {
                val acknowledged = received.indexOfFirst { it is ClientboundBlockChangedAckPacket && it.sequence() == sequence }
                val changed = received.indexOfFirst { it is ClientboundBlockUpdatePacket && it.pos == block && it.blockState.isAir }
                check(acknowledged >= 0) { "a tick started before the client had its answer" }
                check(changed in 0..<acknowledged) { "the block changed at $changed, after its acknowledgement at $acknowledged" }
            }
            val early = beforeTick > EARLY_NANOS
            if (early) {
                builder.close()
            } else {
                level.setBlockAndUpdate(block, Blocks.STONE.defaultBlockState())
                builder.packets.clear()
                player.next = {
                    received = builder.packets.toList()
                    beforeTick = System.nanoTime() - player.actedAt
                }
                builder.send(ServerboundPlayerActionPacket(ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK, block, Direction.UP, ++sequence))
            }
            early
        }
    }

    private fun scheduleCamera(checks: TickedChecks) {
        val spectator by lazy { players.first() }
        lateinit var camera: ArmorStand
        checks.then("player ticks: a spectator looks through an armor stand's eyes") {
            camera = ArmorStand(level, spot.x, spot.y, spot.z)
            camera.isNoGravity = true
            check(level.addFreshEntity(camera)) { "could not add $camera" }
            spectator.setGameMode(GameType.SPECTATOR)
            spectator.setCamera(camera)
            camera.teleportTo(spot.x + 64, spot.y, spot.z)
        }
        checks.then("player ticks: the spectator's chunks have followed it") {
            check(spectator.lastSectionPos == SectionPos.of(camera)) { "they are around ${spectator.lastSectionPos}, the armor stand is at ${camera.position()}" }
            check(!spectator.movedInWave) { "they changed while other entities ticked" }
            spectator.setCamera(spectator)
            camera.discard()
        }
    }

    private fun scheduleLeaving(checks: TickedChecks) {
        lateinit var leaving: List<TestPlayer>
        checks.then("player ticks: one is kicked in its tick and one fails") {
            leaving = clients.takeLast(2)
            clients.removeAll(leaving)
            val (kicked, failing) = leaving.map { it.player as Player }
            kicked.next = { kicked.connection.disconnect(Component.literal("kicked in the wave")) }
            failing.next = { error("a test player's tick fails") }
        }
        checks.awaitAsync("player ticks: both have left and the others tick on", 40) { leaving.all { level.server.playerList.getPlayer(it.player.uuid) == null } }
    }

    companion object {
        private const val PLAYERS = 8
        private const val ROUNDS = 40
        private const val ITEMS = 12
        /** A player takes an orb every third tick at most. */
        private const val ORBS = 2
        private const val EARLY_NANOS = 10_000_000L

        fun schedule(level: ServerLevel, checks: TickedChecks) = PlayerTickChecks(level).schedule(checks)
    }
}
