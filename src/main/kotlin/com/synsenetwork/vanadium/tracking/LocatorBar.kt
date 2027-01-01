package com.synsenetwork.vanadium.tracking

import com.synsenetwork.vanadium.Vanadium
import com.synsenetwork.vanadium.network.FrameEncoder
import io.netty.buffer.ByteBuf
import io.netty.buffer.Unpooled
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.math.abs
import net.minecraft.core.BlockPos
import net.minecraft.network.protocol.game.ClientboundTrackedWaypointPacket
import net.minecraft.server.level.ChunkTrackingView
import net.minecraft.server.level.ServerPlayer
import net.minecraft.util.Mth
import net.minecraft.world.entity.LivingEntity
import net.minecraft.world.entity.ai.attributes.Attributes
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.phys.Vec3
import net.minecraft.world.waypoints.Waypoint
import net.minecraft.world.waypoints.WaypointTransmitter

/**
 * One level's locator bar: every player is told where each transmitting entity in range is. Vanilla keeps a connection per
 * pair and goes through all of a player's connections, both ways, whenever that player moves: with 100 players that was
 * 36% of the server thread's time (`a413ce0`, 2026-12-31).
 *
 * Here every pair is looked at once per tick, by the jobs of the [EntityTracker]. First [run] encodes, once for everyone,
 * where the transmitters that moved are now; then each player's [Receiver] copies what concerns that player.
 */
class LocatorBar : Runnable {
    private class Change(val entity: LivingEntity, val transmits: Boolean)

    /** What transmits, for `/waypoint list`. */
    val transmitters: MutableSet<WaypointTransmitter> = ConcurrentHashMap.newKeySet()

    /** Transmitters that started, changed their looks or stopped since the last tick, in that order. */
    private val changes = ConcurrentLinkedQueue<Change>()
    private val sourceOf = IdentityHashMap<LivingEntity, Source>()

    /** By slot. A stopped source keeps its slot until every receiver has let go of it. */
    private val sources = ArrayList<Source?>()
    private val stopped = ArrayList<Source>()
    private var enabled = false
    private lateinit var frames: PlayFrames

    /**
     * From any thread; also when an entity that transmits already looks different now. Vanilla's transmitters are all living
     * entities; another mod's own kind builds its connections itself, which nothing here calls.
     */
    fun track(transmitter: WaypointTransmitter) {
        if (transmitter !is LivingEntity) {
            Vanadium.LOGGER.warn("The locator bar cannot show {}: it is not a living entity", transmitter)
            return
        }
        transmitters.add(transmitter)
        changes.add(Change(transmitter, true))
    }

    /** From any thread, for every living entity that leaves the level, whether it transmits or not. */
    fun untrack(transmitter: WaypointTransmitter) {
        if (transmitters.remove(transmitter)) changes.add(Change(transmitter as LivingEntity, false))
    }

    /** While the bar is not [enabled], receivers let go of everything. */
    fun prepare(enabled: Boolean, frames: PlayFrames) {
        this.enabled = enabled
        this.frames = frames
        while (true) {
            val change = changes.poll() ?: break
            val source = sourceOf[change.entity]
            when {
                source == null -> if (change.transmits) start(change.entity)
                change.transmits -> source.restyle = true
                else -> {
                    sourceOf.remove(change.entity)
                    source.stopped = true
                    stopped.add(source)
                }
            }
        }
    }

    private fun start(entity: LivingEntity) {
        var slot = sources.indexOf(null)
        if (slot < 0) {
            slot = sources.size
            sources.add(null)
        }
        val source = Source(entity, slot)
        sources[slot] = source
        sourceOf[entity] = source
    }

    fun finish() {
        for (source in stopped) sources[source.slot] = null
        stopped.clear()
    }

    override fun run() {
        if (!enabled) return
        for (slot in 0 until sources.size) {
            val source = sources[slot]
            if (source != null && !source.stopped) source.collect()
        }
    }

    private fun append(packet: ClientboundTrackedWaypointPacket, out: ByteBuf) {
        check(FrameEncoder.get().encode(packet, frames.protocol, frames.threshold, out)) { "could not encode $packet" }
    }

    /** An entity that transmits, as it was when this tick's changes were collected. */
    private inner class Source(val entity: LivingEntity, val slot: Int) {
        var stopped = false

        /** The icon may have changed: everyone needs it again. */
        var restyle = true

        var transmitting = false
        var spectator = false
        var position: Vec3 = Vec3.ZERO
        var range = 0.0
        var icon: Waypoint.Icon = Waypoint.Icon.NULL
        var iconChanged = false

        /** What receivers get that see the entity's block, and what those get that only see its chunk. */
        var blockFrame = ByteArray(0)
        var blockChanged = false
        private var block: BlockPos = BlockPos.ZERO
        var chunkFrame = ByteArray(0)
        var chunkChanged = false
        var chunk: ChunkPos = ChunkPos.ZERO

        fun collect() {
            // Vanilla hides an entity until its first tick is over.
            transmitting = !entity.firstTick
            spectator = entity.isSpectator
            position = entity.position()
            range = entity.getAttributeValue(Attributes.WAYPOINT_TRANSMIT_RANGE)
            iconChanged = restyle
            restyle = false
            if (iconChanged) icon = entity.waypointIcon().cloneAndAssignStyle(entity)
            blockChanged = iconChanged || entity.blockPosition().distManhattan(block) > SILENT_BLOCKS
            if (blockChanged) {
                block = entity.blockPosition()
                blockFrame = encode(ClientboundTrackedWaypointPacket.addWaypointPosition(entity.uuid, icon, block))
            }
            chunkChanged = iconChanged || entity.chunkPosition() != chunk
            if (chunkChanged) {
                chunk = entity.chunkPosition()
                chunkFrame = encode(ClientboundTrackedWaypointPacket.addWaypointChunk(entity.uuid, icon, chunk))
            }
        }

        private fun encode(packet: ClientboundTrackedWaypointPacket): ByteArray {
            val out = Unpooled.buffer(64)
            append(packet, out)
            return out.array().copyOf(out.readableBytes())
        }
    }

    /** What one player's locator bar shows. The player's job is the only one to touch it while the waves run. */
    inner class Receiver(private val player: ServerPlayer) {
        /** By slot: [HIDDEN], [BLOCK], [CHUNK] or [ANGLE], and the last angle sent. */
        private var shown = ByteArray(0)
        private var angles = FloatArray(0)

        fun update(area: ChunkTrackingView.Positioned?, out: ByteBuf) {
            if (shown.size < sources.size) {
                shown = shown.copyOf(sources.size + SPARE_SLOTS)
                angles = angles.copyOf(shown.size)
            }
            // Before anything else: a player who respawned transmits under the same UUID again.
            for (source in stopped) hide(source, out)
            val range = if (enabled) player.getAttributeValue(Attributes.WAYPOINT_RECEIVE_RANGE) else 0.0
            for (slot in 0 until sources.size) {
                val source = sources[slot]
                if (source == null || source.stopped) continue
                val next = choose(source, range, area)
                val before = shown[slot]
                when (next) {
                    HIDDEN -> hide(source, out)
                    BLOCK -> if (before != BLOCK || source.blockChanged) out.writeBytes(source.blockFrame)
                    CHUNK -> if (before != CHUNK || source.chunkChanged) out.writeBytes(source.chunkFrame)
                    ANGLE -> showAngle(source, before != ANGLE || source.iconChanged, out)
                }
                shown[slot] = next
            }
        }

        /** By the rules of `LivingEntity.makeWaypointConnectionWith`. */
        private fun choose(source: Source, range: Double, area: ChunkTrackingView.Positioned?): Byte {
            if (range <= 0.0 || area == null || !source.transmitting || source.entity === player) return HIDDEN
            val distance = source.position.distanceToSqr(player.position())
            if (!player.isSpectator) {
                val reach = minOf(source.range, range)
                if (source.spectator || distance >= reach * reach) return HIDDEN
                if (source.entity.isVehicle && source.entity.hasIndirectPassenger(player)) return HIDDEN
            }
            if (distance > REALLY_FAR * REALLY_FAR) return ANGLE
            val visible = ChunkTrackingView.isInViewDistance(area.center.x(), area.center.z(), area.viewDistance, source.chunk.x(), source.chunk.z())
            return if (visible) BLOCK else CHUNK
        }

        private fun showAngle(source: Source, again: Boolean, out: ByteBuf) {
            val direction = player.position().subtract(source.position).rotateClockwise90()
            val angle = Mth.atan2(direction.z(), direction.x()).toFloat()
            if (!again && abs(angle - angles[source.slot]) <= SILENT_ANGLE) return
            angles[source.slot] = angle
            append(ClientboundTrackedWaypointPacket.addWaypointAzimuth(source.entity.uuid, source.icon, angle), out)
        }

        private fun hide(source: Source, out: ByteBuf) {
            if (shown[source.slot] == HIDDEN) return
            shown[source.slot] = HIDDEN
            append(ClientboundTrackedWaypointPacket.removeWaypoint(source.entity.uuid), out)
        }

        /** The player leaves the level, but its client keeps the bar. */
        fun clear(out: ByteBuf) {
            for (slot in 0 until minOf(shown.size, sources.size)) {
                val source = sources[slot]
                if (source != null) hide(source, out)
            }
        }
    }

    private companion object {
        const val HIDDEN: Byte = 0
        const val BLOCK: Byte = 1
        const val CHUNK: Byte = 2
        const val ANGLE: Byte = 3
        const val SPARE_SLOTS = 16

        /**
         * How far an entity may be from the block its receivers know. A client that has the entity shows its body's position
         * instead while the two are at most three blocks apart, and the body is a few ticks behind the server.
         */
        const val SILENT_BLOCKS = 1

        /** Vanilla's half a degree. */
        const val SILENT_ANGLE = 0.008726646f
        const val REALLY_FAR = WaypointTransmitter.REALLY_FAR_DISTANCE.toDouble()
    }
}
