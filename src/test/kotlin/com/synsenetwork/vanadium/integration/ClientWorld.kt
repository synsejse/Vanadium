package com.synsenetwork.vanadium.integration

import com.synsenetwork.vanadium.live.TestPlayer
import java.util.UUID
import net.minecraft.core.Holder
import net.minecraft.network.protocol.Packet
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket
import net.minecraft.network.protocol.game.ClientboundAnimatePacket
import net.minecraft.network.protocol.game.ClientboundDamageEventPacket
import net.minecraft.network.protocol.game.ClientboundEntityEventPacket
import net.minecraft.network.protocol.game.ClientboundEntityPositionSyncPacket
import net.minecraft.network.protocol.game.ClientboundHurtAnimationPacket
import net.minecraft.network.protocol.game.ClientboundMoveEntityPacket
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket
import net.minecraft.network.protocol.game.ClientboundRotateHeadPacket
import net.minecraft.network.protocol.game.ClientboundSetCameraPacket
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket
import net.minecraft.network.protocol.game.ClientboundSetEntityLinkPacket
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket
import net.minecraft.network.protocol.game.ClientboundSetEquipmentPacket
import net.minecraft.network.protocol.game.ClientboundSetPassengersPacket
import net.minecraft.network.protocol.game.ClientboundSoundEntityPacket
import net.minecraft.network.protocol.game.ClientboundSoundPacket
import net.minecraft.network.protocol.game.ClientboundTakeItemEntityPacket
import net.minecraft.network.protocol.game.ClientboundTrackedWaypointPacket
import net.minecraft.network.protocol.game.ClientboundUpdateAttributesPacket
import net.minecraft.network.protocol.game.ClientboundUpdateMobEffectPacket
import net.minecraft.network.protocol.game.VecDeltaCodec
import net.minecraft.world.effect.MobEffect
import net.minecraft.world.entity.EntityType
import net.minecraft.world.entity.PositionPath
import net.minecraft.world.phys.Vec3
import net.minecraft.world.waypoints.TrackedWaypoint
import net.minecraft.world.waypoints.TrackedWaypointManager

/**
 * What a client knows about entities, going by the packets it received: which ones it has, where, which way they face, who
 * rides whom, what happened to them, and what its locator bar shows. A client ignores packets about entities it does not
 * have, which hides a server's mistakes; here they fail, except for the few that vanilla sends whether it has them or not.
 */
internal class ClientWorld(private val name: String, private val client: TestPlayer) : TrackedWaypointManager {
    /** One entity. */
    class Seen(val type: EntityType<*>, position: Vec3, var yRot: Float, var headRot: Float, var movement: Vec3) {
        val codec = VecDeltaCodec().apply { base = position }
        val position: Vec3 get() = codec.base
        val events = ArrayList<Byte>()
        val effects = HashSet<Holder<MobEffect>>()

        /** What a mod has told of it ([TrackingPayload]). */
        var announced = false
        var dismissed = false

        /** How often it moved, and how many ticks that took by what the packets say. */
        var moves = 0
        var ticks = 0
    }

    private val seen = HashMap<Int, Seen>()
    private val vehicles = HashMap<Int, Int>()

    /** The locator bar, by the entity's UUID. */
    val waypoints = HashMap<UUID, TrackedWaypoint>()

    /** Packets about entities so far. */
    var updates = 0L
        private set

    /** Whom it looks through the eyes of, by the last packet that named an entity it has. */
    var camera = client.player.id
        private set

    /** Where something sounded, and the entities that did, until the caller clears them. */
    val sounds = ArrayList<Vec3>()
    val soundingEntities = ArrayList<Int>()

    val ids: Set<Int> get() = seen.keys

    operator fun get(id: Int): Seen = seen.getValue(id)

    fun vehicle(id: Int): Int? = vehicles[id]

    /** Takes in what arrived since the last call. */
    fun read() {
        val packets = client.packets
        while (true) apply(packets.poll() ?: return)
    }

    private fun apply(packet: Packet<*>) {
        when (packet) {
            is ClientboundAddEntityPacket -> {
                val entity = Seen(packet.type, Vec3(packet.x, packet.y, packet.z), packet.yRot, packet.yHeadRot, packet.movement)
                check(seen.put(packet.id, entity) == null) { "$name got entity ${packet.id} (${packet.type}) twice" }
            }
            is ClientboundRemoveEntitiesPacket -> for (id in packet.entityIds.toIntArray()) {
                val entity = checkNotNull(seen.remove(id)) { "$name lost entity $id, which it does not have" }
                check(entity.announced && entity.dismissed) { "no mod heard that $name lost entity $id" }
                vehicles.remove(id)
                vehicles.values.removeIf { it == id }
            }
            is ClientboundMoveEntityPacket -> {
                val entity = known(MOVED.getInt(packet), packet) ?: return
                if (packet.hasPosition()) move(entity, packet.positionDelta.decode(entity.codec))
                if (packet.hasRotation()) entity.yRot = packet.yRot
            }
            is ClientboundEntityPositionSyncPacket -> {
                val entity = known(packet.id(), packet) ?: return
                move(entity, packet.position())
                entity.yRot = packet.yRot()
            }
            is ClientboundRotateHeadPacket -> known(TURNED.getInt(packet), packet)?.headRot = packet.yHeadRot
            is ClientboundSetEntityMotionPacket -> known(packet.id(), packet)?.movement = packet.movement()
            is ClientboundSetEntityDataPacket -> known(packet.id(), packet)
            is ClientboundEntityEventPacket -> known(HAPPENED.getInt(packet), packet)?.events?.add(packet.eventId)
            is ClientboundSetEquipmentPacket -> known(packet.entity, packet)
            is ClientboundUpdateAttributesPacket -> known(packet.entityId, packet)
            is ClientboundSetEntityLinkPacket -> known(packet.sourceId, packet)
            is ClientboundTakeItemEntityPacket -> known(packet.itemId, packet)
            is ClientboundAnimatePacket -> known(packet.id, packet)
            is ClientboundHurtAnimationPacket -> known(packet.id(), packet)
            is ClientboundDamageEventPacket -> known(packet.entityId(), packet)
            is ClientboundUpdateMobEffectPacket -> seen[packet.entityId]?.effects?.add(packet.effect)
            is ClientboundSetCameraPacket -> {
                val id = WATCHED.getInt(packet)
                if (id == client.player.id || id in seen) camera = id
            }
            is ClientboundSoundPacket -> sounds.add(Vec3(packet.x, packet.y, packet.z))
            is ClientboundSoundEntityPacket -> {
                known(packet.id, packet)
                soundingEntities.add(packet.id)
            }
            is ClientboundCustomPayloadPacket -> {
                val payload = packet.payload()
                if (payload !is TrackingPayload) return
                val entity = known(payload.entity, packet) ?: return
                if (payload.starts) entity.announced = true else entity.dismissed = true
            }
            is ClientboundSetPassengersPacket -> {
                // A passenger's spawn names its vehicle, which may only come after it; its own spawn seats them then.
                if (packet.vehicle !in seen) return
                vehicles.values.removeIf { it == packet.vehicle }
                for (id in packet.passengers) if (id in seen) vehicles[id] = packet.vehicle
            }
            is ClientboundTrackedWaypointPacket -> packet.apply(this)
        }
    }

    private fun move(entity: Seen, path: PositionPath) {
        entity.codec.base = path.endPosition()
        entity.moves++
        if (path is PositionPath.Stepped) entity.ticks += path.steps().sumOf { it.tickOffset() }
    }

    override fun trackWaypoint(waypoint: TrackedWaypoint) {
        updates++
        waypoints[waypoint.id().orThrow()] = waypoint
    }

    override fun updateWaypoint(waypoint: TrackedWaypoint) {
        updates++
        checkNotNull(waypoints[waypoint.id().orThrow()]) { "$name got an update for a waypoint it does not have" }.update(waypoint)
    }

    override fun untrackWaypoint(waypoint: TrackedWaypoint) {
        updates++
        checkNotNull(waypoints.remove(waypoint.id().orThrow())) { "$name lost a waypoint it does not have" }
    }

    /** Null for the player's own entity, which the client does not track. */
    private fun known(id: Int, packet: Packet<*>): Seen? {
        updates++
        if (id == client.player.id) return null
        return checkNotNull(seen[id]) { "$name got ${packet.type()} for entity $id, which it does not have" }
    }

    private companion object {
        /** These packets do not tell whose they are, except by looking the entity up in a level. */
        val MOVED = ClientboundMoveEntityPacket::class.java.getDeclaredField("entityId").apply { isAccessible = true }
        val TURNED = ClientboundRotateHeadPacket::class.java.getDeclaredField("entityId").apply { isAccessible = true }
        val HAPPENED = ClientboundEntityEventPacket::class.java.getDeclaredField("entityId").apply { isAccessible = true }
        val WATCHED = ClientboundSetCameraPacket::class.java.getDeclaredField("cameraId").apply { isAccessible = true }
    }
}
