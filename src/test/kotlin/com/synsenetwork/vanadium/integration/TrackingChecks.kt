package com.synsenetwork.vanadium.integration

import com.synsenetwork.vanadium.live.TestPlayer
import com.synsenetwork.vanadium.tracking.EntityTrackerAccess
import com.synsenetwork.vanadium.tracking.Slice
import com.synsenetwork.vanadium.tracking.Tracked
import com.synsenetwork.vanadium.tracking.TrackedAccess
import java.util.Optional
import java.util.SplittableRandom
import kotlin.math.abs
import kotlin.math.sqrt
import net.minecraft.core.BlockPos
import net.minecraft.network.protocol.common.ServerboundClientInformationPacket
import net.minecraft.network.protocol.game.ServerboundClientCommandPacket
import net.minecraft.server.level.ChunkTrackingView
import net.minecraft.server.level.ClientInformation
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.sounds.SoundEvents
import net.minecraft.sounds.SoundSource
import net.minecraft.util.Mth
import net.minecraft.world.effect.MobEffectInstance
import net.minecraft.world.effect.MobEffects
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.EntityTypes
import net.minecraft.world.entity.LivingEntity
import net.minecraft.world.entity.UpdateInterval
import net.minecraft.world.entity.ai.attributes.Attributes
import net.minecraft.world.entity.animal.pig.Pig
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.GameType
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.gamerules.GameRules
import net.minecraft.world.phys.Vec3
import net.minecraft.world.scores.Team
import net.minecraft.world.scores.TeamColor
import net.minecraft.world.waypoints.TrackedWaypoint
import net.minecraft.world.waypoints.Waypoint
import net.minecraft.world.waypoints.WaypointTransmitter.EntityBlockConnection
import net.minecraft.world.waypoints.WaypointTransmitter.EntityChunkConnection

/**
 * Clients in a crowd whose members move, mount, come and go, while the clients themselves teleport, ride, respawn,
 * spectate, leave and join. After every tick each client must have exactly the entities it should see, and its locator
 * bar must show what vanilla's would; once everything stands still, it must have the entities where the server does. The
 * clients see more mobs than they hear of at the full rate. A mod's listeners send them something about every entity
 * that comes or goes ([TrackingPayload]).
 */
internal class TrackingChecks private constructor(private val level: ServerLevel) {
    private data class Viewer(val client: TestPlayer, val world: ClientWorld)

    private class Facing(private val yaw: Float) : TrackedWaypoint.Camera {
        override fun yaw() = yaw

        override fun position(): Vec3 = Vec3.ZERO
    }

    private val random = SplittableRandom(26)
    /** The world spawn's chunk: a player that dies here respawns here, under the same entity ID. */
    private val centre = ChunkPos.containing(level.respawnData.pos())
    private val mobs = ArrayList<Pig>()

    /** Of [mobs], those that fall, on a platform. The others hang in the air. */
    private val hoppers = ArrayList<Pig>()

    /** Mobs that took a ride of one tick to a place nearby. */
    private val hitchhikers = ArrayList<Pig>()
    private val tracker = (level.chunkSource.chunkMap as EntityTrackerAccess).`vanadium$tracker`()

    /** Transmitters that no level has, so that they can be anywhere without a loaded chunk. */
    private val beacons = ArrayList<Pig>()
    private val viewers = ArrayList<Viewer>()
    private var narrow: Tracked? = null
    private var round = 0

    private fun schedule(checks: TickedChecks) {
        checks.then("tracking: load the area") {
            for (x in -AREA..AREA) for (z in -AREA..AREA) level.setChunkForced(centre.x() + x, centre.z() + z, true)
        }
        checks.awaitAsync("tracking: the area to tick entities", 150) {
            (-AREA..AREA).all { x -> (-AREA..AREA).all { z -> level.isPositionEntityTicking(BlockPos.containing(place(x, z))) } }
        }
        checks.then("tracking: the crowd and its clients join") {
            repeat(MOBS) { mobs.add(join(somewhere(AREA))) }
            for (x in 0..15) for (z in 0..15) level.setBlockAndUpdate(platform(x, z), Blocks.STONE.defaultBlockState())
            // They must come to rest, which mobs that push each other do not.
            level.server.scoreboard.addPlayerTeam(ALOOF).collisionRule = Team.CollisionRule.NEVER
            repeat(HOPPERS) { hoppers.add(joinHopper()) }
            mobs.addAll(hoppers)
            repeat(BEACONS) { beacons.add(beacon()) }
            repeat(3) { addViewer() }
        }
        checks.awaitAsync("tracking: the clients have their chunks", 150) {
            viewers.forEach(::compare)
            viewers.all { it.client.player.connection.hasClientLoaded() && it.world.ids.size > MOBS / 8 }
        }
        checks.until("tracking: $ROUNDS ticks of churn") {
            viewers.forEach(::compare)
            if (round == ROUNDS) return@until true
            churn()
            beacons.forEach(::moveBeacon)
            disturbViewers()
            round++
            false
        }
        var still = 0
        checks.until("tracking: everything stands still") {
            viewers.forEach(::compare)
            ++still == SETTLE_TICKS
        }
        checks.awaitAsync("tracking: every chunk in view arrives", 100) {
            viewers.forEach(::compare)
            viewers.all { viewer -> level.allEntities.all { !shouldSee(viewer.client.player, it, 0) || it.id in viewer.world.ids } }
        }
        checks.then("tracking: every client has the crowd where the server has it") { viewers.forEach(::comparePositions) }
        scheduleRates(checks)
        scheduleNewcomers(checks)
        scheduleRange(checks)
        checks.then("tracking: clean up") {
            println("TRACKING_CHECKS_PASSED mobs=$MOBS rounds=$ROUNDS updates=${viewers.sumOf { it.world.updates }}")
            viewers.forEach { it.client.close() }
            mobs.forEach { it.discard() }
            for (x in 0..15) for (z in 0..15) level.setBlockAndUpdate(platform(x, z), Blocks.AIR.defaultBlockState())
            level.server.scoreboard.removePlayerTeam(checkNotNull(level.server.scoreboard.getPlayerTeam(ALOOF)))
            beacons.forEach(level.waypointManager::untrackWaypoint)
            for (x in -AREA..AREA) for (z in -AREA..AREA) level.setChunkForced(centre.x() + x, centre.z() + z, false)
        }
    }

    /** A client hears of a walking mob at every update, and its updates cover the time between them. */
    private fun scheduleRates(checks: TickedChecks) {
        class Walker(val mob: Pig, val seen: ClientWorld.Seen) {
            val moves = seen.moves
            val ticks = seen.ticks
        }

        var walkers = emptyList<Walker>()
        var waited = 0
        checks.then("tracking: a client in the middle of the crowd") {
            // They would be the nearest, and do not walk.
            hoppers.forEach { it.discard() }
            mobs.removeAll(hoppers)
            val to = place(0, 0)
            viewers[0].client.player.teleportTo(to.x, to.y, to.z)
        }
        checks.awaitAsync("tracking: it sees the crowd", 100) {
            compare(viewers[0])
            viewers[0].client.player.connection.hasClientLoaded() && viewers[0].world.ids.size > MOBS / 8
        }
        checks.then("tracking: the crowd starts to walk") {
            val world = viewers[0].world
            walkers = mobs.filter { !it.isPassenger && !it.isVehicle && it.id in world.ids }.map { Walker(it, world[it.id]) }
            check(walkers.size > MOBS / 8) { "only ${walkers.size} mobs in view" }
        }
        var step = 0
        checks.until("tracking: the crowd walks") {
            for (walker in walkers) {
                walker.mob.setPos(walker.mob.position().add(0.05, 0.0, 0.0))
                walker.mob.yHeadRot += 10f
            }
            ++step == WALK_TICKS
        }
        checks.until("tracking: the crowd stops") {
            compare(viewers[0])
            ++waited == SETTLE_TICKS
        }
        checks.then("tracking: how often the client heard of the walkers, and where it has them") {
            val world = viewers[0].world
            for (walker in walkers) {
                // Whoever walked out of view and maybe back is new to the client.
                if (walker.mob.id !in world.ids || world[walker.mob.id] !== walker.seen) continue
                val moves = walker.seen.moves - walker.moves
                val ticks = walker.seen.ticks - walker.ticks
                // Besides, a mob is told of once in 60 ticks, whether it moves or not.
                check(abs(moves - WALK_TICKS / PIG_INTERVAL) <= 3) { "${walker.mob}: $moves updates in $WALK_TICKS ticks" }
                check(abs(ticks - WALK_TICKS) <= 2 * PIG_INTERVAL) { "${walker.mob}: its updates cover $ticks of $WALK_TICKS ticks" }
            }
            comparePositions(viewers[0])
        }
    }

    /** What happens to a mob in the very tick it is added, when no client has it, must not be lost. */
    private fun scheduleNewcomers(checks: TickedChecks) {
        var loud: Pig? = null
        var brief: Pig? = null
        fun beside(viewer: Viewer) = join(viewer.client.player.position().add(2.0, 0.0, 2.0))
        fun sound(mob: Pig) = level.playSound(null, mob, SoundEvents.TRIDENT_THROW, SoundSource.NEUTRAL, 1f, 1f)
        checks.then("tracking: a new mob is heard, and another is gone in the same tick") {
            val world = viewers[0].world
            world.read()
            world.sounds.clear()
            world.soundingEntities.clear()
            loud = beside(viewers[0]).also {
                sound(it)
                level.broadcastEntityEvent(it, EVENT)
            }
            brief = beside(viewers[0]).also {
                level.broadcastEntityEvent(it, EVENT)
                it.discard()
            }
        }
        checks.then("tracking: the client heard of both") {
            val world = viewers[0].world
            world.read()
            for (mob in listOf(checkNotNull(loud), checkNotNull(brief))) {
                check(mob.id in world.ids && world[mob.id].events == listOf(EVENT)) { "the client missed what $mob did in its first tick" }
            }
            val from = checkNotNull(loud).position()
            check(world.sounds.any { it.distanceTo(from) < 0.5 }) { "nothing sounded at $from, but at ${world.sounds}" }
            sound(checkNotNull(loud))
        }
        checks.then("tracking: one has left, the other's sounds follow it") {
            val world = viewers[0].world
            world.read()
            check(checkNotNull(brief).id !in world.ids, "an entity that is gone stayed")
            check(world.soundingEntities == listOf(checkNotNull(loud).id)) { "sounds came from ${world.soundingEntities}, not from $loud" }
        }
        checks.then("tracking: a player watches through a new mob, and another one mounts one") {
            val watching = viewers[0].client.player
            watching.setGameMode(GameType.SPECTATOR)
            watching.setCamera(checkNotNull(loud))
            loud = beside(viewers[0])
            watching.setCamera(checkNotNull(loud))
            brief = beside(viewers[1]).also { it.addEffect(MobEffectInstance(MobEffects.SPEED, 1000)) }
            check(viewers[1].client.player.startRiding(checkNotNull(brief), true, false), "the player did not mount")
        }
        checks.then("tracking: their clients know whom") {
            viewers.forEach { it.world.read() }
            val (watching, watches) = viewers[0]
            check(watches.camera == checkNotNull(loud).id) { "the client watches through ${watches.camera}, not $loud" }
            check(viewers[1].world[checkNotNull(brief).id].effects == setOf(MobEffects.SPEED), "the client does not know its mount's effects")
            watching.player.setCamera(null)
            watching.player.setGameMode(GameType.CREATIVE)
            viewers[1].client.player.stopRiding()
            mobs.add(checkNotNull(loud))
            mobs.add(checkNotNull(brief))
        }
        checks.then("tracking: every client still has what it should") { viewers.forEach(::compare) }
    }

    /** An entity type whose range is shorter than the view distance: none of vanilla's is, at this fixture's distance. */
    private fun scheduleRange(checks: TickedChecks) {
        val mob by lazy(LazyThreadSafetyMode.NONE) { Pig(EntityTypes.PIG, level) }
        fun moveTo(blocks: Double) = mob.setPos(viewers[0].client.player.position().add(blocks, 0.0, 0.0))
        fun seen(): Boolean {
            viewers[0].world.read()
            return mob.id in viewers[0].world.ids
        }
        checks.then("tracking: an entity with a range of 16 blocks, 15 blocks away") {
            moveTo(15.0)
            val tracked = with(level.chunkSource.chunkMap) { TrackedEntity(mob, 16, UpdateInterval.periodic(3), true) }
            narrow = (tracked as TrackedAccess).`vanadium$tracked`().also(tracker::add)
        }
        checks.then("tracking: it is in range, and moves a little out of it") {
            check(seen(), "an entity in range was not spawned")
            moveTo(16.0 + Slice.MARGIN - 2)
        }
        checks.then("tracking: it stays, and moves on") {
            check(seen(), "an entity just out of range did not stay")
            moveTo(16.0 + Slice.MARGIN + 2)
        }
        checks.then("tracking: it is gone, and comes nearer") {
            check(!seen(), "an entity out of range stayed")
            moveTo(-16.0 - Slice.MARGIN + 2)
        }
        checks.then("tracking: it is still gone, and comes back") {
            check(!seen(), "an entity out of range was spawned")
            moveTo(-15.0)
        }
        checks.then("tracking: it is in range again") {
            check(seen(), "an entity that came back was not spawned")
            tracker.remove(checkNotNull(narrow))
        }
        checks.then("tracking: its tracker is removed") { check(!seen(), "a removed entity stayed") }
    }

    private fun place(x: Int, z: Int) = Vec3((centre.x() + x) * 16 + 8.0, HEIGHT, (centre.z() + z) * 16 + 8.0)

    private fun somewhere(chunks: Int): Vec3 {
        val reach = chunks * 16.0
        return place(0, 0).add(random.nextDouble(-reach, reach), 0.0, random.nextDouble(-reach, reach))
    }

    private fun join(position: Vec3): Pig {
        val mob = Pig(EntityTypes.PIG, level)
        mob.setPos(position)
        mob.isNoAi = true
        mob.isNoGravity = true
        mob.setPersistenceRequired()
        if (random.nextInt(10) == 0) transmit(mob, random.nextDouble(20.0, 60.0))
        check(level.addFreshEntity(mob)) { "could not add $mob" }
        return mob
    }

    private fun platform(x: Int, z: Int) = BlockPos(centre.minBlockX + x, HEIGHT.toInt() - 1, centre.minBlockZ + z)

    private fun joinHopper(): Pig {
        val mob = Pig(EntityTypes.PIG, level)
        mob.setPos(Vec3.atBottomCenterOf(platform(random.nextInt(1, 15), random.nextInt(1, 15)).above()))
        mob.removeAllGoals { true }
        mob.setPersistenceRequired()
        level.server.scoreboard.addPlayerToTeam(mob.scoreboardName, checkNotNull(level.server.scoreboard.getPlayerTeam(ALOOF)))
        check(level.addFreshEntity(mob)) { "could not add $mob" }
        return mob
    }

    /** They walk a little, jump, and never leave the platform. The last ones have landed when the churn ends. */
    private fun hop() {
        if (round > ROUNDS - LANDING_TICKS) return
        for (mob in hoppers) {
            if (!mob.onGround() || random.nextInt(4) != 0) continue
            val inward = place(0, 0).subtract(mob.position()).scale(0.02)
            mob.deltaMovement = inward.add(random.nextDouble(-0.1, 0.1), if (random.nextBoolean()) 0.42 else 0.0, random.nextDouble(-0.1, 0.1))
            mob.needsSync = true
        }
    }

    /** Rides that no update of the mob falls into, between places so near that nobody is told the absolute one. */
    private fun hitchhike() {
        for (mob in hitchhikers) mob.stopRiding()
        hitchhikers.clear()
        repeat(6) {
            val rider = mobs[random.nextInt(mobs.size)]
            val vehicle = mobs[random.nextInt(mobs.size)]
            if (rider === vehicle || rider in hoppers || vehicle in hoppers || rider.isPassenger || rider.isVehicle || vehicle.isPassenger || vehicle.isVehicle) return@repeat
            rider.setPos(rider.position().add(0.3, 0.0, 0.0))
            vehicle.setPos(rider.position().add(1.0, 0.0, 0.0))
            if (rider.startRiding(vehicle, true, false)) hitchhikers.add(rider)
        }
    }

    private fun transmit(mob: Pig, range: Double) {
        checkNotNull(mob.getAttribute(Attributes.WAYPOINT_TRANSMIT_RANGE)).baseValue = range
    }

    private fun beacon(): Pig {
        val mob = Pig(EntityTypes.PIG, level)
        transmit(mob, random.nextDouble(100.0, 1000.0))
        // As after its first tick.
        mob.firstTick = false
        moveBeacon(mob)
        level.waypointManager.trackWaypoint(mob)
        return mob
    }

    /** Most take a step; the others go in sight, out of sight, or so far away that only their direction shows. */
    private fun moveBeacon(mob: Pig) {
        when (random.nextInt(8)) {
            0 -> mob.setPos(somewhere(AREA))
            1 -> mob.setPos(somewhere(1).add(200.0, 0.0, 0.0))
            2 -> mob.setPos(somewhere(1).add(0.0, 0.0, -500.0))
            else -> mob.setPos(mob.position().add(random.nextDouble(-0.7, 0.7), random.nextDouble(-0.2, 0.2), random.nextDouble(-0.7, 0.7)))
        }
    }

    private fun addViewer() {
        val name = "$VIEWER${viewers.size}"
        val client = TestPlayer(level, name, somewhere(1))
        client.player.setGameMode(GameType.CREATIVE)
        viewers.add(Viewer(client, ClientWorld(name, client)))
    }

    private fun churn() {
        hop()
        hitchhike()
        for (mob in mobs) {
            if (mob in hoppers || mob in hitchhikers) continue
            when (random.nextInt(10)) {
                0 -> mob.setPos(somewhere(AREA))
                in 1..4 -> mob.setPos(mob.position().add(random.nextDouble(-0.5, 0.5), 0.0, random.nextDouble(-0.5, 0.5)))
                5 -> mob.yHeadRot = random.nextDouble(360.0).toFloat()
                6 -> mob.stopRiding()
                7 -> mob.yRot = random.nextDouble(360.0).toFloat()
            }
        }
        repeat(4) {
            val rider = mobs[random.nextInt(mobs.size)]
            val vehicle = mobs[random.nextInt(mobs.size)]
            if (rider !== vehicle && rider !in hoppers && vehicle !in hoppers) rider.startRiding(vehicle, true, false)
        }
        // Their slots go to others within a few ticks.
        repeat(6) {
            val leaving = mobs[random.nextInt(mobs.size)]
            if (leaving in hoppers) return@repeat
            mobs.remove(leaving)
            leaving.discard()
            mobs.add(join(somewhere(AREA)))
        }
        // Gone before any client can have heard of it.
        join(somewhere(1)).discard()
    }

    private fun disturbViewers() {
        val (first, second, third) = viewers
        if (round % 5 == 0) {
            val to = somewhere(1)
            second.client.player.teleportTo(to.x, to.y, to.z)
        }
        val scoreboard = level.server.scoreboard
        when (round) {
            5 -> {
                val team = scoreboard.addPlayerTeam(TEAM)
                team.setColor(Optional.of(TeamColor.DARK_AQUA))
                scoreboard.addPlayerToTeam(third.client.player.scoreboardName, team)
            }
            8 -> checkNotNull(scoreboard.getPlayerTeam(TEAM)).setColor(Optional.of(TeamColor.BLACK))
            10 -> first.client.player.kill(level)
            11 -> first.client.send(ServerboundClientCommandPacket(ServerboundClientCommandPacket.Action.PERFORM_RESPAWN))
            12 -> scoreboard.removePlayerTeam(checkNotNull(scoreboard.getPlayerTeam(TEAM)))
            13 -> check(third.client.player.startRiding(mobs.first { it.isTransmittingWaypoint && it !in hoppers }, true, false)) { "the viewer did not mount" }
            15 -> second.client.player.setGameMode(GameType.SPECTATOR)
            20 -> level.gameRules.set(GameRules.LOCATOR_BAR, false, level.server)
            23 -> level.gameRules.set(GameRules.LOCATOR_BAR, true, level.server)
            25 -> second.client.player.setGameMode(GameType.CREATIVE)
            30 -> {
                val defaults = ClientInformation.createDefault()
                first.client.send(ServerboundClientInformationPacket(ClientInformation(defaults.language, 4, defaults.chatVisibility,
                    defaults.chatColors, defaults.modelCustomisation, defaults.mainHand, defaults.textFilteringEnabled, defaults.allowsListing,
                    defaults.particleStatus)))
            }
            35 -> {
                third.client.close()
                viewers.remove(third)
                addViewer()
            }
        }
    }

    /** Whether [entity] is in the player's view and range, or at most [margin] blocks out of range. */
    private fun shouldSee(player: ServerPlayer, entity: Entity, margin: Int): Boolean {
        val view = player.chunkTrackingView as ChunkTrackingView.Positioned
        val at = entity.blockPosition()
        val dx = at.x - player.blockX
        val dz = at.z - player.blockZ
        val reach = minOf(entity.type.clientTrackingRange(), view.viewDistance()) * 16 + margin
        return entity !== player && dx * dx + dz * dz <= reach * reach && view.contains(entity.chunkPosition()) && entity.broadcastToPlayer(player)
    }

    private fun compare(viewer: Viewer) {
        viewer.world.read()
        val player = viewer.client.player
        var known = 0
        for (entity in level.allEntities) {
            if (entity.id in viewer.world.ids) {
                known++
                check(shouldSee(player, entity, Slice.MARGIN)) { "round $round: ${player.scoreboardName} still has $entity" }
                val seen = viewer.world[entity.id]
                check(seen.announced && !seen.dismissed) { "round $round: no mod heard that ${player.scoreboardName} has $entity" }
            } else if (shouldSee(player, entity, 0)) {
                // Its client does not have the chunk yet.
                check(player.connection.chunkSender.isPending(entity.chunkPosition().pack())) {
                    "round $round: ${player.scoreboardName} lacks $entity"
                }
            }
        }
        check(known == viewer.world.ids.size) {
            val gone = viewer.world.ids.filter { level.getEntity(it) == null }.map { "$it (${viewer.world[it].type} at ${viewer.world[it].position})" }
            "round $round: ${player.scoreboardName} has entities that are gone: $gone"
        }
        compareWaypoints(viewer)
    }

    private fun compareWaypoints(viewer: Viewer) {
        val player = viewer.client.player
        var known = 0
        for (transmitter in level.waypointManager.transmitters()) {
            val entity = transmitter as LivingEntity
            val shown = viewer.world.waypoints[entity.uuid]
            // Vanilla's own decision, on how things are at the end of this tick.
            val connection = if (level.gameRules.get(GameRules.LOCATOR_BAR)) entity.makeWaypointConnectionWith(player).orElse(null) else null
            val whose = "round $round: on the locator bar of ${player.scoreboardName}, $entity"
            if (connection == null) {
                check(shown == null) { "$whose should not be" }
                continue
            }
            checkNotNull(shown) { "$whose is missing" }
            known++
            val icon = entity.waypointIcon().cloneAndAssignStyle(entity)
            check(shown.icon().style == icon.style && rgb(shown.icon()) == rgb(icon)) { "$whose has the wrong icon" }
            val direction = player.position().subtract(entity.position()).rotateClockwise90()
            val angle = Mth.atan2(direction.z, direction.x).toFloat()
            val exact = when (connection) {
                is EntityBlockConnection -> TrackedWaypoint.setPosition(entity.uuid, icon, entity.blockPosition())
                is EntityChunkConnection -> TrackedWaypoint.setChunk(entity.uuid, icon, entity.chunkPosition())
                else -> TrackedWaypoint.setAzimuth(entity.uuid, icon, angle)
            }
            check(shown.javaClass == exact.javaClass) { "$whose is a ${shown.javaClass.simpleName}, not a ${exact.javaClass.simpleName}" }
            when (connection) {
                // Half a block's diagonal, and the one block it may move unsaid.
                is EntityBlockConnection -> check(shown.distanceSquared(entity) < 1.9 * 1.9) { "$whose is ${sqrt(shown.distanceSquared(entity))} blocks off" }
                is EntityChunkConnection -> check(shown.distanceSquared(entity) == exact.distanceSquared(entity)) { "$whose is in another chunk" }
                else -> {
                    val off = shown.yawAngleToCamera(level, Facing(Math.toDegrees(angle.toDouble()).toFloat())) { 0f }
                    check(abs(off) < 0.51) { "$whose is $off degrees off" }
                }
            }
        }
        check(known == viewer.world.waypoints.size) { "round $round: the locator bar of ${player.scoreboardName} shows who is gone" }
    }

    /** The client gets no alpha. */
    private fun rgb(icon: Waypoint.Icon) = icon.color.map { it and 0xFFFFFF }

    private fun comparePositions(viewer: Viewer) {
        var compared = 0
        for (mob in mobs) {
            if (mob.id !in viewer.world.ids) continue
            val seen = viewer.world[mob.id]
            check(Mth.packDegrees(seen.yRot) == Mth.packDegrees(mob.yRot) && Mth.packDegrees(seen.headRot) == Mth.packDegrees(mob.yHeadRot)) {
                "$mob faces ${mob.yRot} and looks to ${mob.yHeadRot}, on the client ${seen.yRot} and ${seen.headRot}"
            }
            val vehicle = mob.vehicle
            // At the edge of a client's range it may know only one of the two.
            if (vehicle != null && vehicle.id !in viewer.world.ids) continue
            check(viewer.world.vehicle(mob.id) == vehicle?.id) {
                "$mob rides ${vehicle?.id}, on the client ${viewer.world.vehicle(mob.id)}"
            }
            // A client moves passengers with their vehicle.
            if (vehicle != null) continue
            val distance = seen.position.distanceTo(mob.trackingPosition())
            check(distance < 0.01) { "$mob is $distance blocks away from where the client has it" }
            compared++
            // Not told of what gravity gives a mob on the ground, but of the end of its fall.
            if (mob in hoppers) check(seen.movement.lengthSqr() < 0.3 * 0.3) { "$mob stands, on the client it moves by ${seen.movement}" }
        }
        check(compared > MOBS / 8) { "only $compared mobs to compare" }
    }

    companion object {
        private const val MOBS = 300
        private const val BEACONS = 12
        private const val TEAM = "tracking_checks"
        const val VIEWER = "Viewer"
        private const val HOPPERS = 30
        private const val ALOOF = "tracking_aloof"
        private const val ROUNDS = 60

        /** A jump's twelve ticks, and until the mob has stopped sliding. */
        private const val LANDING_TICKS = 25

        /** Honey particles, which no mob here shows by itself. */
        private const val EVENT: Byte = 53
        /** Chunks around the centre: more than a client sees, so that the crowd also moves in and out of view. */
        private const val AREA = 4
        private const val HEIGHT = 100.0
        /** Every how many ticks the clients hear of a pig that moves. */
        private const val PIG_INTERVAL = 3
        private const val SETTLE_TICKS = 4 * PIG_INTERVAL
        private const val WALK_TICKS = 60

        fun schedule(level: ServerLevel, checks: TickedChecks) = TrackingChecks(level).schedule(checks)
    }
}
