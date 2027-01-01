package com.synsenetwork.vanadium.collections

import it.unimi.dsi.fastutil.longs.AbstractLong2ObjectMap
import it.unimi.dsi.fastutil.longs.Long2ObjectMap
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet
import it.unimi.dsi.fastutil.objects.ObjectSet
import it.unimi.dsi.fastutil.objects.ObjectSets
import java.util.BitSet
import java.util.Optional
import net.minecraft.core.SectionPos
import net.minecraft.world.level.ChunkPos

/**
 * A `SectionStorage`'s sections by chunk column, for a world of [height] sections from [bottom] up. Columns without points
 * of interest, which is nearly all of them, share one object, so loading one is a single write. With a write per section,
 * the terrain around 20 players who had just arrived took the server thread 1.4 s (December 2026).
 *
 * Reads take no lock. A column never changes; a write replaces it.
 */
class SectionColumns<V : Any>(private val bottom: Int, private val height: Int) : AbstractLong2ObjectMap<Optional<V>>() {
    /** [sections] from the bottom up, null where none is stored; [occupied] marks those that are not empty. */
    private class Column<V>(val sections: Array<Optional<V>?>, val occupied: BitSet) {
        val isWhole = sections.none { it == null }
    }

    private val columns = ConcurrentLongObjectMap<Column<V>>()
    private val empty = Column<V>(Array(height) { Optional.empty() }, BitSet())

    /** Stores [chunk]'s column without any points of interest, unless it is there. */
    fun addEmpty(chunk: Long) {
        columns.putIfAbsent(chunk, empty)
    }

    /**
     * Which sections of a column hold something, counted from the bottom, or null when it is not loaded, or only in part: vanilla
     * stores its sections one by one, and C2ME removes them so. Never write to it.
     */
    fun occupied(chunk: Long): BitSet? {
        val column = columns.get(chunk) ?: return null
        return if (column.isWhole) column.occupied else null
    }

    override fun get(key: Long): Optional<V>? {
        val column = columns.get(chunkOf(key)) ?: return null
        return column.sections.getOrNull(indexOf(key))
    }

    override fun put(key: Long, value: Optional<V>): Optional<V>? {
        require(indexOf(key) in 0 until height) { "${SectionPos.of(key)} is outside the world" }
        return write(key, value)
    }

    override fun remove(key: Long): Optional<V>? = if (indexOf(key) in 0 until height) write(key, null) else null

    private fun write(key: Long, value: Optional<V>?): Optional<V>? {
        val index = indexOf(key)
        var previous: Optional<V>? = null
        columns.compute(chunkOf(key)) { _, column ->
            previous = column?.sections?.get(index)
            val sections = column?.sections?.copyOf() ?: arrayOfNulls(height)
            sections[index] = value
            if (sections.all { it == null }) return@compute null
            val occupied = column?.occupied?.clone() as BitSet? ?: BitSet(height)
            occupied.set(index, value != null && value.isPresent)
            Column(sections, occupied)
        }
        return previous
    }

    override val size: Int get() = columns.values.sumOf { column -> column.sections.count { it != null } }

    override fun isEmpty(): Boolean = columns.isEmpty()

    /** A copy. */
    override fun long2ObjectEntrySet(): ObjectSet<Long2ObjectMap.Entry<Optional<V>>> {
        val entries = ObjectOpenHashSet<Long2ObjectMap.Entry<Optional<V>>>()
        for (column in columns.long2ObjectEntrySet()) {
            val x = ChunkPos.getX(column.longKey)
            val z = ChunkPos.getZ(column.longKey)
            for ((index, section) in column.value.sections.withIndex()) {
                if (section != null) entries.add(BasicEntry(SectionPos.asLong(x, bottom + index, z), section))
            }
        }
        return ObjectSets.unmodifiable(entries)
    }

    private fun indexOf(section: Long): Int = SectionPos.y(section) - bottom

    private fun chunkOf(section: Long): Long = ChunkPos.pack(SectionPos.x(section), SectionPos.z(section))
}
