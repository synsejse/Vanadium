package com.synsenetwork.vanadium.collections

import it.unimi.dsi.fastutil.HashCommon
import it.unimi.dsi.fastutil.longs.AbstractLong2ObjectMap
import it.unimi.dsi.fastutil.longs.AbstractLongSet
import it.unimi.dsi.fastutil.longs.Long2ObjectFunction
import it.unimi.dsi.fastutil.longs.Long2ObjectMap
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import it.unimi.dsi.fastutil.longs.LongIterator
import it.unimi.dsi.fastutil.longs.LongObjectBiConsumer
import it.unimi.dsi.fastutil.longs.LongSet
import it.unimi.dsi.fastutil.objects.AbstractObjectCollection
import it.unimi.dsi.fastutil.objects.AbstractObjectSet
import it.unimi.dsi.fastutil.objects.ObjectCollection
import it.unimi.dsi.fastutil.objects.ObjectIterator
import java.util.function.BiFunction
import java.util.function.LongFunction

/**
 * Stand-in for the light engines' section maps (`DataLayerStorageMap.map`, typed [Long2ObjectOpenHashMap]) whose
 * [clone] shares structure. Each light batch that changed a section publishes a clone of the whole updating map as
 * the readable snapshot; vanilla's `clone` copied every entry, a few MB per world and batch on the light thread
 * (24% of sampled allocation in the 9ddf48f mixed bench, 2026-12-03). Here keys hash by column cell into [SHARDS]
 * plain maps, a clone copies only the shard table, and either side copies a shared shard before its first write
 * to it, so a batch costs the table plus the shards it touched. Synthetic, 2026-12-03: with 260k sections a vanilla
 * clone allocated 8 MiB, this one 9 KiB plus 50-70 KiB per updated 3x3x3 neighbourhood.
 *
 * Writes are no more thread-safe than vanilla's (one writer per map, the light engine's thread). A shard reachable
 * from more than one map is never written again by any of them, so a clone published through a volatile field (or
 * any other safe publication) can be read from every thread while its source keeps changing. Shards keep the null
 * default; this map translates absent keys to its own default return value. The superclass storage is never used,
 * so every method that would read it is overridden.
 */
class CopyOnWriteLongObjectOpenHashMap<V> private constructor(
    private val shards: Array<Long2ObjectOpenHashMap<V>?>,
    private var count: Int,
) : Long2ObjectOpenHashMap<V>(0), Long2ObjectMap<V> {
    /** Shards only this map references, written in place; a clone clears it on both sides. */
    private val owned = BooleanArray(SHARDS)

    constructor() : this(arrayOfNulls(SHARDS), 0)

    // Override the Java accessor; its same-named superclass field is unused storage.
    @Suppress("PROPERTY_HIDES_JAVA_FIELD")
    override val size: Int get() = count

    override fun isEmpty(): Boolean = count == 0

    override fun get(k: Long): V? {
        val shard = shards[shardIndex(k)] ?: return defRetValue
        val value = shard.get(k)
        if (value != null || defRetValue == null || shard.containsKey(k)) return value
        return defRetValue
    }

    override fun containsKey(k: Long): Boolean {
        val shard = shards[shardIndex(k)] ?: return false
        return shard.containsKey(k)
    }

    override fun containsValue(value: V): Boolean {
        for (shard in shards) {
            if (shard != null && shard.containsValue(value)) return true
        }
        return false
    }

    override fun put(k: Long, v: V): V? {
        val shard = writable(shardIndex(k))
        val before = shard.size
        val old = shard.put(k, v)
        if (shard.size == before) return old
        count++
        return defRetValue
    }

    override fun remove(k: Long): V? {
        val index = shardIndex(k)
        val shard = shards[index]
        // A miss must not copy a shared shard.
        if (shard == null || !shard.containsKey(k)) return defRetValue
        count--
        return writable(index).remove(k)
    }

    override fun putAll(from: Map<out Long, V>) {
        for ((k, v) in from) put(k, v)
    }

    // The interface defaults are written in get/containsKey/put/remove, so they honour copy-on-write and the default.
    override fun getOrDefault(k: Long, defaultValue: V?): V? = super<Long2ObjectMap>.getOrDefault(k, defaultValue)

    override fun putIfAbsent(k: Long, v: V): V? = super<Long2ObjectMap>.putIfAbsent(k, v)

    override fun remove(k: Long, v: Any?): Boolean = super<Long2ObjectMap>.remove(k, v)

    override fun replace(k: Long, oldValue: V, v: V): Boolean = super<Long2ObjectMap>.replace(k, oldValue, v)

    override fun replace(k: Long, v: V): V? = super<Long2ObjectMap>.replace(k, v)

    override fun computeIfAbsent(k: Long, mappingFunction: LongFunction<out V>): V =
        super<Long2ObjectMap>.computeIfAbsent(k, mappingFunction)

    override fun computeIfAbsent(key: Long, mappingFunction: Long2ObjectFunction<out V>): V =
        super<Long2ObjectMap>.computeIfAbsent(key, mappingFunction)

    override fun computeIfPresent(k: Long, remappingFunction: BiFunction<in Long, in V, out V?>): V? =
        super<Long2ObjectMap>.computeIfPresent(k, remappingFunction)

    override fun compute(k: Long, remappingFunction: BiFunction<in Long, in V?, out V?>): V? =
        super<Long2ObjectMap>.compute(k, remappingFunction)

    override fun merge(k: Long, v: V, remappingFunction: BiFunction<in V, in V, out V?>): V? =
        super<Long2ObjectMap>.merge(k, v, remappingFunction)

    /** Drops every shard rather than clearing it: shared shards stay intact for the other maps. */
    override fun clear() {
        shards.fill(null)
        owned.fill(false)
        count = 0
    }

    override fun forEach(consumer: LongObjectBiConsumer<in V>) {
        for (shard in shards) shard?.forEach(consumer)
    }

    /** Fastutil's hash is the sum of its entries' hashes, so the shards' hashes add up to it. */
    override fun hashCode(): Int {
        var hash = 0
        for (shard in shards) {
            if (shard != null) hash += shard.hashCode()
        }
        return hash
    }

    override fun ensureCapacity(capacity: Int) = Unit

    override fun trim(): Boolean = true

    override fun trim(n: Int): Boolean = true

    /** Shares every shard with the copy; both sides copy a shard before writing it again. */
    override fun clone(): CopyOnWriteLongObjectOpenHashMap<V> {
        owned.fill(false)
        val copy = CopyOnWriteLongObjectOpenHashMap(shards.copyOf(), count)
        copy.defaultReturnValue(defRetValue)
        return copy
    }

    private fun writable(index: Int): Long2ObjectOpenHashMap<V> {
        val shard = shards[index]
        if (shard != null && owned[index]) return shard
        val copy = if (shard == null) Long2ObjectOpenHashMap<V>() else shard.clone()
        shards[index] = copy
        owned[index] = true
        return copy
    }

    override fun long2ObjectEntrySet(): Long2ObjectMap.FastEntrySet<V> = entryView

    private val entryView = object : AbstractObjectSet<Long2ObjectMap.Entry<V>>(), Long2ObjectMap.FastEntrySet<V> {
        override val size: Int get() = count

        override fun iterator(): ObjectIterator<Long2ObjectMap.Entry<V>> = object : ShardIterator(), ObjectIterator<Long2ObjectMap.Entry<V>> {
            override fun next(): Long2ObjectMap.Entry<V> {
                advance()
                return Entry(lastKey, lastValue)
            }
        }

        override fun fastIterator(): ObjectIterator<Long2ObjectMap.Entry<V>> = iterator()

        override fun contains(element: Long2ObjectMap.Entry<V>): Boolean {
            val key = element.longKey
            return containsKey(key) && get(key) == element.value
        }

        override fun clear() = this@CopyOnWriteLongObjectOpenHashMap.clear()
    }

    // Override the Java accessor; its same-named superclass field is unused storage.
    @Suppress("PROPERTY_HIDES_JAVA_FIELD")
    override val keys: LongSet get() = keyView

    private val keyView = object : AbstractLongSet() {
        override val size: Int get() = count

        override fun iterator(): LongIterator = object : ShardIterator(), LongIterator {
            override fun nextLong(): Long {
                advance()
                return lastKey
            }
        }

        override fun contains(k: Long): Boolean = containsKey(k)

        override fun remove(k: Long): Boolean {
            if (!containsKey(k)) return false
            this@CopyOnWriteLongObjectOpenHashMap.remove(k)
            return true
        }

        override fun clear() = this@CopyOnWriteLongObjectOpenHashMap.clear()
    }

    // Override the Java accessor; its same-named superclass field is unused storage.
    @Suppress("PROPERTY_HIDES_JAVA_FIELD")
    override val values: ObjectCollection<V> get() = valueView

    private val valueView = object : AbstractObjectCollection<V>() {
        override val size: Int get() = count

        override fun iterator(): ObjectIterator<V> = object : ShardIterator(), ObjectIterator<V> {
            override fun next(): V {
                advance()
                return lastValue
            }
        }

        override fun contains(element: V): Boolean = containsValue(element)

        override fun clear() = this@CopyOnWriteLongObjectOpenHashMap.clear()
    }

    /**
     * Walks the shards one at a time. A shard that this map stops owning, or replaces with a copy, during the walk is
     * still walked as it was: it is never written again, and removals go to this map's current copy instead.
     */
    private abstract inner class ShardIterator {
        private var index = -1
        /** The shard being walked, which may no longer be `shards[index]`. */
        private var shard: Long2ObjectOpenHashMap<V>? = null
        private var entries: ObjectIterator<Long2ObjectMap.Entry<V>>? = null
        protected var lastKey = 0L
        @Suppress("UNCHECKED_CAST")
        protected var lastValue: V = null as V

        /** Where the last returned entry came from, kept apart since hasNext may move on to the next shard. */
        private var lastIndex = -1
        private var lastShard: Long2ObjectOpenHashMap<V>? = null
        private var lastEntries: ObjectIterator<Long2ObjectMap.Entry<V>>? = null

        fun hasNext(): Boolean {
            while (true) {
                val current = entries
                if (current != null && current.hasNext()) return true
                if (index + 1 >= SHARDS) return false
                index++
                val next = shards[index]
                shard = next
                entries = next?.long2ObjectEntrySet()?.fastIterator()
            }
        }

        protected fun advance() {
            if (!hasNext()) throw NoSuchElementException()
            val current = checkNotNull(entries) { "hasNext found no shard" }
            val entry = current.next()
            lastKey = entry.longKey
            lastValue = entry.value
            lastIndex = index
            lastShard = shard
            lastEntries = current
        }

        fun remove() {
            val removeIndex = lastIndex
            check(removeIndex >= 0) { "next() was not called, or the element was already removed" }
            lastIndex = -1
            if (!owned[removeIndex] || shards[removeIndex] !== lastShard) {
                this@CopyOnWriteLongObjectOpenHashMap.remove(lastKey)
                return
            }
            checkNotNull(lastEntries) { "no shard iterator for the last entry" }.remove()
            count--
        }
    }

    /** Writes through to the map, which copies a shared shard first. */
    private inner class Entry(key: Long, value: V) : AbstractLong2ObjectMap.BasicEntry<V>(key, value) {
        @Suppress("UNCHECKED_CAST")
        override fun setValue(value: V): V {
            this.value = value
            // The key is present, so put answers its previous value, not the default.
            return put(longKey, value) as V
        }
    }

    internal companion object {
        /** A power of two; a clone copies one table slot per shard. */
        const val SHARDS = 1024

        /** Cells of 4x4 section columns: a block's 3x3x3 neighbourhood of sections spans at most four cells. */
        private const val CELL_BITS = 2

        /**
         * Packed `SectionPos` keys hold x in bits 42..63 and z in bits 20..41 (both signed), y in bits 0..19; the
         * arithmetic shifts floor negative coordinates. Every key, packed position or not, maps to some shard.
         */
        @JvmStatic
        fun shardIndex(key: Long): Int {
            val cellX = key shr (42 + CELL_BITS)
            val cellZ = (key shl 22) shr (42 + CELL_BITS)
            return HashCommon.mix((cellX shl 32) xor cellZ).toInt() and (SHARDS - 1)
        }
    }
}
