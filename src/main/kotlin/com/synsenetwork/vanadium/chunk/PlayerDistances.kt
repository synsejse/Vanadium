package com.synsenetwork.vanadium.chunk

import it.unimi.dsi.fastutil.longs.Long2ByteMap
import it.unimi.dsi.fastutil.longs.LongArrayList
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import java.util.function.LongPredicate
import kotlin.math.abs
import net.minecraft.world.level.ChunkPos

/**
 * How many chunks away the nearest player is, for every chunk within [range] of one, which is [farthest] at first.
 * Vanilla keeps these distances with a general graph propagation, which visits the eight neighbours of every chunk that
 * changes; around a player they are just rings. The chunks that have a certain player as the nearest one reach that
 * player without a gap, so the first ring without such a chunk ends the work: in a crowd a player's step costs next to
 * nothing.
 *
 * [distances] holds what is known, its default value for all other chunks, and changes only through [write]. It may be read
 * at any time; the rest holds this object's monitor.
 */
class PlayerDistances(private val distances: Long2ByteMap, private val farthest: Int, private val write: Write) {
    /** Sets a chunk's distance; the map's default value forgets it. */
    fun interface Write {
        fun set(chunk: Long, distance: Int)
    }

    private val far = distances.defaultReturnValue().toInt()
    private var range = farthest

    /** The chunks with a player, as of the last [update]. */
    private val occupied = LongOpenHashSet()
    private val changed = LongOpenHashSet()
    private val near = LongArrayList()

    /** Whether an [update] is due. Read by workers. */
    @Volatile
    var hasChanges = false
        private set

    init {
        require(farthest < far) { "the distances' default value $far is within the range $farthest" }
    }

    /** The first player came into [chunk] or the last one left it. */
    @Synchronized
    fun change(chunk: Long) {
        changed.add(chunk)
        hasChanges = true
    }

    /** Makes up for every [change]; [hasPlayer] tells where the players are now. */
    @Synchronized
    fun update(hasPlayer: LongPredicate) {
        // First those who came: a player's step to the next chunk then changes each distance at most once.
        var chunks = changed.iterator()
        while (chunks.hasNext()) {
            val chunk = chunks.nextLong()
            if (hasPlayer.test(chunk) && occupied.add(chunk)) enter(chunk)
        }
        chunks = changed.iterator()
        while (chunks.hasNext()) {
            val chunk = chunks.nextLong()
            if (!hasPlayer.test(chunk) && occupied.remove(chunk)) leave(chunk)
        }
        changed.clear()
        hasChanges = false
    }

    /** [chunks] beyond [farthest], which a server's simulation distance may be, are as many as that. */
    @Synchronized
    fun setRange(chunks: Int) {
        val next = minOf(chunks, farthest)
        if (next == range) return
        range = next
        for (chunk in distances.keys.toLongArray()) write.set(chunk, far)
        val players = occupied.iterator()
        while (players.hasNext()) enter(players.nextLong())
    }

    private fun enter(chunk: Long) {
        for (ring in 0..range) {
            val nearer = onRing(chunk, ring) { at ->
                val nearer = distances.get(at) > ring
                if (nearer) write.set(at, ring)
                nearer
            }
            if (!nearer) return
        }
    }

    private fun leave(chunk: Long) {
        near.clear()
        val others = occupied.iterator()
        while (others.hasNext()) {
            val other = others.nextLong()
            if (distance(chunk, other) <= 2 * range) near.add(other)
        }
        for (ring in 0..range) {
            val nearest = onRing(chunk, ring) { at ->
                val nearest = distances.get(at).toInt() == ring
                if (nearest) {
                    val next = distanceToNear(at)
                    if (next != ring) write.set(at, next)
                }
                nearest
            }
            if (!nearest) return
        }
    }

    private fun distanceToNear(chunk: Long): Int {
        var least = Int.MAX_VALUE
        for (i in 0 until near.size) least = minOf(least, distance(chunk, near.getLong(i)))
        return if (least <= range) least else far
    }

    private fun distance(a: Long, b: Long) = maxOf(abs(ChunkPos.getX(a) - ChunkPos.getX(b)), abs(ChunkPos.getZ(a) - ChunkPos.getZ(b)))

    /** Visits the chunks at the distance [ring] from [center]; whether [visit] was true for one of them. */
    private inline fun onRing(center: Long, ring: Int, visit: (Long) -> Boolean): Boolean {
        val x = ChunkPos.getX(center)
        val z = ChunkPos.getZ(center)
        if (ring == 0) return visit(center)
        var any = false
        for (offset in -ring..ring) {
            if (visit(ChunkPos.pack(x + offset, z - ring))) any = true
            if (visit(ChunkPos.pack(x + offset, z + ring))) any = true
        }
        for (offset in 1 - ring until ring) {
            if (visit(ChunkPos.pack(x - ring, z + offset))) any = true
            if (visit(ChunkPos.pack(x + ring, z + offset))) any = true
        }
        return any
    }
}
