package com.synsenetwork.vanadium.navigation

import com.synsenetwork.vanadium.collections.ConcurrentLongObjectMap
import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos

/**
 * Where collision shapes changed in one level, for mobs that are on their way somewhere. Vanilla has each changed block
 * ask every walking mob whether its path is affected, which froze a crowded server for seconds during `/fill` and TNT.
 * Here a change is one write, and each mob looks once per tick, in its own tick, at what changed since it last looked.
 * So it reacts one tick later than in vanilla at most, and nothing but the mob itself touches its navigation.
 *
 * Any thread [note]s changes. The server thread [publish]es them before an entity wave, which then reads them. The last [KEPT]
 * publications stay, for mobs whose tick had to wait.
 */
class BlockChanges {
    private val noted = ConcurrentLongObjectMap<Box>()
    private val published = Array(KEPT) { emptyArray<Box>() }

    /** The number of the last publication. One without changes does not count. */
    var latest = 0
        private set

    fun note(pos: BlockPos) {
        val section = SectionPos.asLong(pos)
        val box = noted.get(section) ?: noted.putIfAbsent(section, Box(pos)) ?: return
        box.include(pos)
    }

    fun publish() {
        if (noted.isEmpty()) return
        latest++
        published[latest and (KEPT - 1)] = noted.values.toTypedArray()
        noted.clear()
    }

    /**
     * Whether a change published after number [seen] is closer to a point than [distance], measured to the block's center as in
     * vanilla. True as well when more were published than are kept, since nobody knows then.
     */
    fun nearSince(seen: Int, x: Double, y: Double, z: Double, distance: Double): Boolean {
        if (latest - seen > KEPT) return true
        for (number in seen + 1..latest) {
            for (box in published[number and (KEPT - 1)]) if (box.distanceSquared(x, y, z) < distance * distance) return true
        }
        return false
    }

    /** The changed blocks of one section. One box for all of them makes a mob look at a path once too often, never too rarely. */
    private class Box(pos: BlockPos) {
        private var minX = pos.x
        private var minY = pos.y
        private var minZ = pos.z
        private var maxX = pos.x
        private var maxY = pos.y
        private var maxZ = pos.z

        @Synchronized
        fun include(pos: BlockPos) {
            minX = minOf(minX, pos.x)
            minY = minOf(minY, pos.y)
            minZ = minOf(minZ, pos.z)
            maxX = maxOf(maxX, pos.x)
            maxY = maxOf(maxY, pos.y)
            maxZ = maxOf(maxZ, pos.z)
        }

        fun distanceSquared(x: Double, y: Double, z: Double): Double {
            val dx = outside(x, minX, maxX)
            val dy = outside(y, minY, maxY)
            val dz = outside(z, minZ, maxZ)
            return dx * dx + dy * dy + dz * dz
        }

        /** How far [value] lies outside the block centers from [min] to [max]. */
        private fun outside(value: Double, min: Int, max: Int): Double = maxOf(min + 0.5 - value, value - (max + 0.5), 0.0)
    }

    private companion object {
        /** A power of two: three seconds of a world in which something changes in every tick. */
        const val KEPT = 64
    }
}
