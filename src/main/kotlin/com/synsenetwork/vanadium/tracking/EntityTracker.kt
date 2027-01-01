package com.synsenetwork.vanadium.tracking

import com.synsenetwork.vanadium.network.ConnectionAccess
import com.synsenetwork.vanadium.network.FrameEncoder
import io.netty.buffer.ByteBuf
import io.netty.buffer.ByteBufAllocator
import io.netty.buffer.Unpooled
import it.unimi.dsi.fastutil.ints.IntArrayList
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.math.abs
import net.minecraft.core.BlockPos
import net.minecraft.network.ProtocolInfo
import net.minecraft.network.RegistryFriendlyByteBuf
import net.minecraft.network.protocol.Packet
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket
import net.minecraft.network.protocol.game.GameProtocols
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ChunkTrackingView
import net.minecraft.server.level.DistanceManager
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.vehicle.minecart.AbstractMinecart
import net.minecraft.world.entity.vehicle.minecart.NewMinecartBehavior
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.gamerules.GameRules

/** How frames for this server's players are encoded: the play protocol and the server's compression threshold. */
class PlayFrames(server: MinecraftServer) {
    val protocol: ProtocolInfo<*> = GameProtocols.CLIENTBOUND_TEMPLATE.bind(RegistryFriendlyByteBuf.decorator(server.registryAccess()))
    val threshold: Int = server.compressionThreshold
}

/**
 * One level's entity tracking: which player sees which entity, and what the players are told about it. Replaces the
 * scans in `ChunkMap.tick`, `move`, `addEntity` and `removeEntity`.
 *
 * Every tick ends with two flat waves ([TrackingStage]):
 * 1. Each [Slice] of 64 entities notes where they are and has the changes of every watched one
 *    (`ServerEntity.sendChanges`) encoded once.
 * 2. Each player's [View] tests every entity against the player, spawns what came into range, removes what left, and
 *    copies the frames of all others it sees into one buffer for the player's outbox.
 *
 * Then the server thread updates the watchers (`seenBy`) and calls what vanilla and mods have to do when a player starts
 * or stops to see an entity: the views have only noted it.
 *
 * Between ticks nothing is kept up to date: entities that come and go are only queued, and a player gets a new one when
 * the tick ends. Nothing about it is lost. What is broadcast before follows its spawn ([Tracked.capture]), its sounds
 * play where it is, and one that is gone again by then still appears for a tick if anything was broadcast about it.
 *
 * An entity appears within vanilla's range, and disappears [Slice.MARGIN] blocks farther, so that it does not flicker at
 * the border. `broadcastToPlayer` is asked when an entity appears, and about players in every tick. Vanilla's own
 * `updatePlayer`, `addPairing` and `removePairing` are never called.
 */
class EntityTracker(private val level: ServerLevel) {
    private val frames by lazy(LazyThreadSafetyMode.NONE) { PlayFrames(level.server) }
    private val locatorBar by lazy(LazyThreadSafetyMode.NONE) { (level.waypointManager as LocatorBarAccess).`vanadium$locatorBar`() }
    private val added = ConcurrentLinkedQueue<Tracked>()
    private val removed = ConcurrentLinkedQueue<Tracked>()
    private val slices = ArrayList<Slice>()
    private val views = ArrayList<View>()

    /** Those the coming waves show for the first time, and of these the ones that are already gone: they leave in the next tick. */
    private val appearing = ArrayList<Tracked>()
    private val passing = ArrayList<Tracked>()

    /** Slots whose entity is gone, free again once every view has let go of it. */
    private val retired = ArrayList<Tracked>()

    /** From any thread; a player only from the server thread. */
    fun add(tracked: Tracked) {
        added.add(tracked)
        val entity = tracked.entity
        if (entity is ServerPlayer) views.add(View(entity))
    }

    /** From any thread; a player only from the server thread. */
    fun remove(tracked: Tracked) {
        tracked.removed = true
        removed.add(tracked)
        val player = tracked.entity as? ServerPlayer ?: return
        val index = views.indexOfFirst { it.player === player }
        if (index >= 0) views.removeAt(index).close()
    }

    /** Queues this tick's work. Between the two waves and until [finish], nothing may add or remove a player. */
    fun prepare(entityJobs: MutableList<Runnable>, playerJobs: MutableList<Runnable>) {
        while (true) {
            val tracked = added.poll() ?: break
            if (tracked.removed && !tracked.leftTraces()) continue
            assignSlot(tracked)
            tracked.appear()
            appearing.add(tracked)
        }
        while (true) {
            val tracked = removed.poll() ?: break
            if (tracked.slot < 0) continue
            if (tracked.presence == Tracked.Presence.APPEARING) {
                passing.add(tracked)
                continue
            }
            slices[tracked.slot shr SLICE_SHIFT].retire(tracked.slot and SLICE_MASK)
            retired.add(tracked)
        }
        locatorBar.prepare(level.gameRules.get(GameRules.LOCATOR_BAR), frames)
        if (views.isEmpty()) return
        entityJobs.add(locatorBar)
        for (slice in slices) if (slice.occupied != 0L) entityJobs.add(slice)
        playerJobs.addAll(views)
    }

    /** After both waves. Not after one that failed: a view may still know an entity whose slot this would free. */
    fun finish() {
        // What it calls may have players join or leave the level.
        for (view in views.toTypedArray()) view.finish()
        for (tracked in retired) {
            slices[tracked.slot shr SLICE_SHIFT].free(tracked.slot and SLICE_MASK)
            tracked.slot = -1
        }
        retired.clear()
        for (tracked in appearing) tracked.appeared()
        appearing.clear()
        removed.addAll(passing)
        passing.clear()
        locatorBar.finish()
    }

    /** The lowest free slot, which keeps the slices in use full. */
    private fun assignSlot(tracked: Tracked) {
        var index = slices.indexOfFirst { it.used != -1L }
        if (index < 0) {
            index = slices.size
            slices.add(Slice(level, frames))
        }
        tracked.slot = (index shl SLICE_SHIFT) or slices[index].assign(tracked)
    }

    /** Whether the clients do not have [entity] yet, which has been in the level since this tick. Any thread. */
    fun isNew(entity: Entity): Boolean {
        val tracker = level.chunkSource.chunkMap.entityMap.get(entity.id) ?: return false
        return (tracker as TrackedAccess).`vanadium$tracked`().presence == Tracked.Presence.QUEUED
    }

    /** What one player sees. Its job is the only one to touch it while the waves run. */
    private inner class View(val player: ServerPlayer) : Runnable {
        /** One word per slice: the slots whose entities the player's client has. */
        private var known = LongArray(0)
        private var visible = LongArray(0)

        /** What appeared and disappeared in this tick, until [finish] has told everyone else. Then the frames wait for it, too. */
        private val arrived = ArrayList<Tracked>()
        private val departed = ArrayList<Tracked>()
        private var held: ByteBuf? = null

        private val waypoints = locatorBar.Receiver(player)
        private var capacity = MIN_OUTPUT

        override fun run() {
            if (known.size < slices.size) {
                known = known.copyOf(slices.size + SPARE_SLICES)
                visible = LongArray(known.size)
            }
            val connection = player.connection
            val area = player.chunkTrackingView as? ChunkTrackingView.Positioned
            val from = player.blockPosition()
            for (i in 0 until slices.size) {
                val slice = slices[i]
                var seen = if (area == null) 0L else slice.inRange(from, area, known[i])
                seen = seen and slice.playersHiddenFrom(player, seen).inv()
                leave(slice, known[i] and seen.inv())
                known[i] = known[i] and seen
                visible[i] = seen
            }
            val out = ByteBufAllocator.DEFAULT.directBuffer(capacity)
            // Before any spawn: a respawned player's new entity has the id of the old one.
            if (departed.isNotEmpty()) append(removalPacket(), out)
            for (turn in 0 until slices.size) {
                // Each job begins elsewhere: those that meet at an entity just added wait until one has encoded its spawn.
                val i = (turn + player.id) % slices.size
                val slice = slices[i]
                slice.copyFrames(known[i], out)
                var arriving = visible[i] and known[i].inv()
                while (arriving != 0L) {
                    val index = arriving.countTrailingZeroBits()
                    arriving = arriving and (arriving - 1)
                    val tracked = checkNotNull(slice.entities[index]) { "an occupied slot without an entity" }
                    // The client drops an entity in a chunk it does not have yet.
                    if (connection.chunkSender.isPending(slice.chunk(index))) continue
                    if (!tracked.entity.broadcastToPlayer(player)) continue
                    out.writeBytes(tracked.spawn(player, frames).frames)
                    arrived.add(tracked)
                    known[i] = known[i] or (1L shl index)
                }
            }
            waypoints.update(area, out)
            capacity = maxOf(MIN_OUTPUT, out.readableBytes() + out.readableBytes() / 8)
            if (arrived.isEmpty() && departed.isEmpty()) send(out) else held = out
        }

        /**
         * On the server thread, after the wave: in vanilla's order, what happens when entities disappear, this tick's
         * frames, and what happens when entities appear. What it calls may have this player leave, and so [close] call it
         * again: nothing is done twice.
         */
        fun finish() {
            while (departed.isNotEmpty()) departed.removeLast().hide(player)
            val out = held
            held = null
            if (out != null) send(out)
            if (arrived.isEmpty()) return
            while (arrived.isNotEmpty()) arrived.removeLast().show(player)
            outbox()?.flush()
        }

        private fun outbox() = (player.connection.connection as ConnectionAccess).`vanadium$outbox`()

        private fun send(out: ByteBuf) {
            val outbox = outbox()
            if (outbox == null || !out.isReadable) {
                out.release()
                return
            }
            outbox.sendFrames(out, frames.threshold)
            outbox.flush()
        }

        /** The player leaves the level; its client may stay in it, as after a death. */
        fun close() {
            finish()
            for (i in 0 until minOf(known.size, slices.size)) leave(slices[i], known[i])
            val out = ByteBufAllocator.DEFAULT.directBuffer(MIN_OUTPUT)
            if (departed.isNotEmpty()) append(removalPacket(), out)
            waypoints.clear(out)
            held = out
            finish()
        }

        private fun leave(slice: Slice, slots: Long) {
            var rest = slots
            while (rest != 0L) {
                departed.add(checkNotNull(slice.entities[rest.countTrailingZeroBits()]) { "a known slot without an entity" })
                rest = rest and (rest - 1)
            }
        }

        private fun removalPacket(): ClientboundRemoveEntitiesPacket {
            val ids = IntArrayList(departed.size)
            for (tracked in departed) ids.add(tracked.entity.id)
            return ClientboundRemoveEntitiesPacket(ids)
        }

        private fun append(packet: Packet<*>, out: ByteBuf) {
            check(FrameEncoder.get().encode(packet, frames.protocol, frames.threshold, out)) { "could not encode $packet" }
        }
    }

    private companion object {
        const val SLICE_SHIFT = 6
        const val SLICE_MASK = Slice.SIZE - 1
        const val SPARE_SLICES = 4
        const val MIN_OUTPUT = 1 shl 10
    }
}

/**
 * Up to 64 entities whose changes are collected by one job into one buffer, in slot order: a player who sees
 * neighbouring slots gets their frames with one copy.
 */
class Slice(private val level: ServerLevel, private val format: PlayFrames) : Runnable {
    val entities = arrayOfNulls<Tracked>(SIZE)

    /** Bits of slots with an entity in the level, and of those that wait for the views to let go of a removed one. */
    var occupied = 0L
        private set
    private var retiring = 0L
    val used: Long get() = occupied or retiring

    private var players = 0L

    /** Where the entities were when their changes were collected, and from how many blocks away they are visible. */
    private val x = IntArray(SIZE)
    private val z = IntArray(SIZE)
    private val range = IntArray(SIZE)

    /** The area all of them are in, and the shortest range. */
    private var minX = 0
    private var maxX = 0
    private var minZ = 0
    private var maxZ = 0
    private var minRange = 0

    /** What changed about them, where each slot's frames end, and the slots that have any. */
    private val frames: ByteBuf = Unpooled.buffer(MIN_BYTES)
    private val ends = IntArray(SIZE)
    private var filled = 0L

    private val tickets: DistanceManager = level.chunkSource.chunkMap.distanceManager

    fun assign(tracked: Tracked): Int {
        val index = used.inv().countTrailingZeroBits()
        entities[index] = tracked
        occupied = occupied or (1L shl index)
        val entity = tracked.entity
        if (entity is ServerPlayer) players = players or (1L shl index)
        return index
    }

    fun retire(index: Int) {
        occupied = occupied and (1L shl index).inv()
        players = players and (1L shl index).inv()
        retiring = retiring or (1L shl index)
    }

    fun free(index: Int) {
        entities[index] = null
        retiring = retiring and (1L shl index).inv()
    }

    override fun run() = FrameEncoder.get().forEverybody(::collect)

    private fun collect() {
        frames.clear()
        filled = 0L
        minX = Int.MAX_VALUE
        maxX = Int.MIN_VALUE
        minZ = Int.MAX_VALUE
        maxZ = Int.MIN_VALUE
        minRange = Int.MAX_VALUE
        for (index in 0 until SIZE) {
            if (occupied ushr index and 1L != 0L) {
                collect(index, checkNotNull(entities[index]) { "an occupied slot without an entity" })
            }
            ends[index] = frames.writerIndex()
            if (ends[index] > start(index)) filled = filled or (1L shl index)
        }
    }

    private fun collect(index: Int, tracked: Tracked) {
        val entity = tracked.entity
        val tracker = tracked.tracker
        val block = entity.blockPosition()
        x[index] = block.x
        z[index] = block.z
        // Vanilla's effective range walks the passengers through a stream, also when there are none.
        range[index] = if (entity.isVehicle) tracker.effectiveRange else level.server.getScaledTrackingDistance(tracker.range)
        if (block.x < minX) minX = block.x
        if (block.x > maxX) maxX = block.x
        if (block.z < minZ) minZ = block.z
        if (block.z > maxZ) maxZ = block.z
        if (range[index] < minRange) minRange = range[index]
        // A player hears about its own changes even when nobody watches.
        if (tracker.seenBy.isEmpty() && entity !is ServerPlayer) {
            // Only sendChanges empties the list of steps that such a minecart keeps for its watchers.
            if (entity is AbstractMinecart) (entity.behavior as? NewMinecartBehavior)?.lerpSteps?.clear()
            return
        }
        val position = entity.position()
        if (position !== tracked.position || entity.needsSync || tickets.inEntityTickingRange(chunk(index))) {
            tracked.position = position
            tracked.collect(this)
        }
    }

    /** Takes a change of the entity that is being collected; false when it cannot be sent as a frame. */
    fun append(packet: Packet<*>): Boolean = FrameEncoder.get().encode(packet, format.protocol, format.threshold, frames)

    /** The chunk slot [index]'s entity was in when its changes were collected. */
    fun chunk(index: Int): Long = ChunkPos.pack(x[index] shr 4, z[index] shr 4)

    /**
     * Slots whose entity a player at [from] sees, who gets the chunks in [area]; those among [known] also when they are a
     * little farther away.
     */
    fun inRange(from: BlockPos, area: ChunkTrackingView.Positioned, known: Long): Long {
        if (occupied == 0L) return 0L
        val sight = area.viewDistance shl 4
        // In a crowd nearly always all are. A circle of that size around the area's own chunk never leaves the area.
        if (from.x shr 4 == area.center.x() && from.z shr 4 == area.center.z()) {
            val width = maxOf(abs(minX - from.x), abs(maxX - from.x)).toLong()
            val depth = maxOf(abs(minZ - from.z), abs(maxZ - from.z)).toLong()
            val shortest = minOf(minRange, sight).toLong()
            if (width * width + depth * depth <= shortest * shortest) return occupied
        }
        var visible = 0L
        var rest = occupied
        while (rest != 0L) {
            val index = rest.countTrailingZeroBits()
            rest = rest and (rest - 1)
            val dx = (x[index] - from.x).toLong()
            val dz = (z[index] - from.z).toLong()
            val margin = if (known ushr index and 1L != 0L) MARGIN else 0
            val reach = (minOf(range[index], sight) + margin).toLong()
            if (dx * dx + dz * dz > reach * reach) continue
            if (area.contains(x[index] shr 4, z[index] shr 4)) visible = visible or (1L shl index)
        }
        return visible
    }

    /** Players among [slots] that [player] must not see: itself, and spectators. Any other entity only asks once, when it appears. */
    fun playersHiddenFrom(player: ServerPlayer, slots: Long): Long {
        var hidden = 0L
        var rest = players and slots
        while (rest != 0L) {
            val index = rest.countTrailingZeroBits()
            rest = rest and (rest - 1)
            val other = checkNotNull(entities[index]) { "an occupied slot without an entity" }.entity
            if (other === player || !other.broadcastToPlayer(player)) hidden = hidden or (1L shl index)
        }
        return hidden
    }

    /** Appends the frames of [slots], one copy per run of neighbours. Slots without frames do not end a run. */
    fun copyFrames(slots: Long, out: ByteBuf) {
        var rest = slots and filled
        val passable = slots or filled.inv()
        while (rest != 0L) {
            val first = rest.countTrailingZeroBits()
            val end = first + (passable ushr first).inv().countTrailingZeroBits()
            val from = start(first)
            out.writeBytes(frames, from, ends[end - 1] - from)
            rest = if (end >= SIZE) 0L else rest and (-1L shl end)
        }
    }

    private fun start(index: Int) = if (index == 0) 0 else ends[index - 1]

    companion object {
        const val SIZE = 64

        /** In blocks. Vanilla looks again only when one of the two enters another section, which has the same effect. */
        const val MARGIN = 16
        private const val MIN_BYTES = 1 shl 12
    }
}
