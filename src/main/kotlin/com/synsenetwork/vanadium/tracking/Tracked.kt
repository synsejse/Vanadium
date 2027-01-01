package com.synsenetwork.vanadium.tracking

import com.synsenetwork.vanadium.mixin.server.level.ServerEntityAccessor
import com.synsenetwork.vanadium.network.FrameEncoder
import com.synsenetwork.vanadium.stage.Frame
import io.netty.buffer.Unpooled
import net.fabricmc.fabric.api.networking.v1.EntityTrackingEvents
import net.minecraft.CrashReport
import net.minecraft.ReportedException
import net.minecraft.network.protocol.Packet
import net.minecraft.network.protocol.game.ClientGamePacketListener
import net.minecraft.network.protocol.game.ClientboundBundlePacket
import net.minecraft.network.protocol.game.ClientboundSetCameraPacket
import net.minecraft.network.protocol.game.ClientboundTeleportEntityPacket
import net.minecraft.network.protocol.game.MovementPacket
import net.minecraft.server.level.ChunkMap
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.LivingEntity
import net.minecraft.world.phys.Vec3

/**
 * What an [EntityTracker] keeps for one entity besides vanilla's tracker. The watchers (`seenBy`) change only on the
 * server thread, outside waves; workers read them in every wave.
 */
class Tracked(val tracker: ChunkMap.TrackedEntity, private val level: ServerLevel) {
    enum class Presence {
        /** Added since the last tracking wave: no client has it. */
        QUEUED,

        /** In its first tracking wave. */
        APPEARING,

        /** Broadcasts go to its watchers. */
        KNOWN,
    }

    /** What makes the entity appear to a client in [tick]: frames for everyone, then what has to be sent to each one itself. */
    class Spawn(val tick: Int, val frames: ByteArray, val rest: List<Packet<*>>)

    val entity: Entity get() = tracker.entity

    /** Set once, when the entity leaves the level; it may never have had a slot. */
    @Volatile var removed = false

    /** Index into the tracker's slices, or -1 without one. Only the server thread assigns it. */
    var slot = -1

    /** Only the server thread changes it, outside waves. */
    var presence = Presence.QUEUED
        private set

    /** What was broadcast about this entity while it was [Presence.QUEUED], for those it appears to first. */
    private var kept: ArrayList<Packet<*>>? = null

    /** Collects this entity's changes at the moment, so that its broadcasts become that slice's frames. */
    var collecting: Slice? = null

    /** The position whose changes were collected last. */
    var position: Vec3? = null

    @Volatile private var spawn: Spawn? = null

    /** Takes a broadcast about this entity; false when it has to go to each watcher itself. */
    fun capture(packet: Packet<*>): Boolean {
        val slice = collecting
        if (slice != null) return slice.append(packet)
        if (presence == Presence.QUEUED) keep(packet)
        return false
    }

    /** Except for where it was: it appears where it is when the tick ends. */
    @Synchronized
    private fun keep(packet: Packet<*>) {
        if (packet is MovementPacket<*> || packet is ClientboundTeleportEntityPacket) return
        val packets = kept ?: ArrayList<Packet<*>>().also { kept = it }
        packets.add(packet)
    }

    /** Whether players would miss something if this entity, already gone, never appeared: an explosion, an orb's sound. */
    fun leftTraces(): Boolean = kept != null && entity !is ServerPlayer

    fun appear() {
        presence = Presence.APPEARING
    }

    fun appeared() {
        presence = Presence.KNOWN
        kept = null
    }

    /** Has the entity's changes since the last time broadcast into [slice]. */
    fun collect(slice: Slice) {
        collecting = slice
        try {
            tracker.serverEntity.sendChanges()
        } catch (failure: Throwable) {
            throw failed(failure)
        } finally {
            collecting = null
        }
    }

    /** What makes this entity appear, the same for everyone it appears to in this tick. For the players' jobs. */
    fun spawn(player: ServerPlayer, format: PlayFrames): Spawn {
        val current = spawn
        if (current != null && current.tick == level.server.tickCount) return current
        return makeSpawn(player, format)
    }

    @Synchronized
    private fun makeSpawn(player: ServerPlayer, format: PlayFrames): Spawn {
        val tick = level.server.tickCount
        val current = spawn
        // Another player's job was faster.
        if (current != null && current.tick == tick) return current
        val packets = ArrayList<Packet<*>>()
        try {
            // An entity nobody watches is not collected, so its state on the wire is out of date. Players always are.
            if (tracker.seenBy.isEmpty() && entity !is ServerPlayer) resync()
            val state = ArrayList<Packet<in ClientGamePacketListener>>()
            tracker.serverEntity.sendPairingData(player, state::add)
            packets.add(ClientboundBundlePacket(state))
        } catch (failure: Throwable) {
            throw failed(failure)
        }
        kept?.let(packets::addAll)
        val out = Unpooled.buffer(256)
        val encoder = FrameEncoder.get()
        var encoded = 0
        encoder.forEverybody {
            while (encoded < packets.size && encoder.encode(packets[encoded], format.protocol, format.threshold, out)) encoded++
        }
        val frames = ByteArray(out.readableBytes())
        out.readBytes(frames)
        val made = Spawn(tick, frames, packets.subList(encoded, packets.size))
        spawn = made
        return made
    }

    /** On the server thread, once the frames of its [spawn] are on their way to [player]: does what vanilla does then. */
    fun show(player: ServerPlayer) {
        val entity = tracker.entity
        val connection = player.connection
        for (packet in checkNotNull(spawn) { "$entity appears without a spawn" }.rest) connection.send(packet)
        if (!tracker.seenBy.add(connection)) return
        entity.startSeenByPlayer(player)
        EntityTrackingEvents.START_TRACKING.invoker().onStartTracking(entity, player)
        // Vanilla sends both only when the player starts to watch or to ride, and a client without the entity ignores them.
        if (player.camera === entity) connection.send(ClientboundSetCameraPacket(entity))
        if (player.vehicle === entity && entity is LivingEntity) level.server.playerList.sendActiveEffects(entity, connection)
        val debug = level.debugSynchronizers()
        if (debug.sleeping) return
        if (tracker.seenBy.size == 1) debug.registerEntity(entity)
        debug.startTrackingEntity(player, entity)
    }

    /** On the server thread, before [player]'s client hears of the removal: ends what [show] started. */
    fun hide(player: ServerPlayer) {
        if (!tracker.seenBy.remove(player.connection)) return
        EntityTrackingEvents.STOP_TRACKING.invoker().onStopTracking(entity, player)
        entity.stopSeenByPlayer(player)
        val debug = level.debugSynchronizers()
        if (tracker.seenBy.isEmpty() && !debug.sleeping) debug.dropEntity(entity)
    }

    /** Brings the state vanilla remembers sending up to date. Nobody watches the entity, so nothing goes out. */
    private fun resync() {
        val entry = tracker.serverEntity
        entity.syncPosition = true
        entity.needsSync = true
        (entry as ServerEntityAccessor).`vanadium$setTeleportDelay`(FORCE_TELEPORT)
        entry.sendChanges()
    }

    private fun failed(failure: Throwable): ReportedException {
        val report = CrashReport.forThrowable(failure, "Tracking entity")
        entity.fillCrashReportCategory(report.addCategory("Entity being tracked"))
        return Frame.failed(level, ReportedException(report))
    }

    private companion object {
        /** Above vanilla's limit, so the next update carries the absolute position. */
        const val FORCE_TELEPORT = 1 shl 16
    }
}
