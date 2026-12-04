package com.synsenetwork.vanadium.collections

import it.unimi.dsi.fastutil.longs.Long2ObjectMap
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import net.minecraft.core.SectionPos

/**
 * The copy-on-write map's own behaviour: clones are independent snapshots that share untouched shards, and a
 * published clone reads consistently while its source keeps changing. The Long2ObjectMap contract is
 * [LongObjectMapContractTest]'s; parity of vanilla's light storages using the map is [LightSnapshotParityTest]'s.
 */
class CopyOnWriteLongObjectOpenHashMapTest {
    @Test
    fun clonesAreIndependentSnapshots() {
        val random = Random(42)
        val map = CopyOnWriteLongObjectOpenHashMap<String>()
        val reference = Long2ObjectOpenHashMap<String>()
        val snapshots = ArrayList<Pair<Long2ObjectOpenHashMap<String>, Long2ObjectOpenHashMap<String>>>()
        repeat(4_000) { step ->
            val key = randomKey(random)
            when (random.nextInt(10)) {
                in 0..5 -> assertEquals(reference.put(key, "v$step"), map.put(key, "v$step"))
                in 6..7 -> assertEquals(reference.remove(key), map.remove(key))
                8 -> snapshots.add(map.clone() to reference.clone())
                else -> {
                    // Writes to a clone must not reach its source or older snapshots.
                    val clone = map.clone()
                    clone.put(key, "clone")
                    clone.remove(randomKey(random))
                    assertEquals(reference, map)
                }
            }
        }
        assertEquals(reference, map)
        assertEquals(reference.hashCode(), map.hashCode())
        for ((snapshot, expected) in snapshots) {
            assertEquals(expected.size, snapshot.size)
            assertEquals(expected, snapshot)
            for (entry in expected.long2ObjectEntrySet()) assertEquals(entry.value, snapshot.get(entry.longKey))
        }
    }

    @Test
    fun viewWritesCopySharedShardsFirst() {
        val map = CopyOnWriteLongObjectOpenHashMap<String>()
        val reference = Long2ObjectOpenHashMap<String>()
        for (x in -9..9) for (y in -2..2) for (z in -9..9) {
            map.put(SectionPos.asLong(x, y, z), "a")
            reference.put(SectionPos.asLong(x, y, z), "a")
        }
        val snapshot = map.clone()

        // Every shard is shared when the walk starts: the first setValue in a shard copies it under the iterator,
        // and hasNext() between next() and remove() may already have moved on to the next shard.
        val entries = map.long2ObjectEntrySet().iterator()
        while (entries.hasNext()) {
            val entry = entries.next()
            val key = entry.longKey
            if (key % 2 == 0L) {
                assertEquals("a", entry.setValue("b"))
                reference.put(key, "b")
            }
            if (key % 3 == 0L) {
                entries.hasNext()
                entries.remove()
                reference.remove(key)
            }
        }
        val keys = map.keys.iterator()
        while (keys.hasNext()) {
            val key = keys.nextLong()
            if (key % 5 == 0L) {
                keys.remove()
                reference.remove(key)
            }
        }
        assertEquals(reference, map)
        assertEquals(reference.size, map.keys.toLongArray().size)
        assertTrue(snapshot.size > map.size && snapshot.values.all { it == "a" }, "view writes on the source reached its clone")

        // The clone's own view writes go to shards it copies first; the source keeps its values.
        snapshot.long2ObjectEntrySet().removeIf { it.longKey % 2 == 0L }
        snapshot.clear()
        assertEquals(0, snapshot.size)
        assertEquals(reference, map)
    }

    @Test
    fun cloneSharesUntouchedShards() {
        val map = CopyOnWriteLongObjectOpenHashMap<String>()
        for (x in -40..40) for (z in -40..40) for (y in -4..19) map.put(SectionPos.asLong(x, y, z), "a")
        val clone = map.clone()
        assertEquals(0, copiedShards(map, clone))
        map.put(SectionPos.asLong(5, 3, -7), "b")
        assertEquals(1, copiedShards(map, clone), "one write copied one shard")
        map.put(SectionPos.asLong(6, 0, -6), "b")
        assertEquals(1, copiedShards(map, clone), "a written shard is copied once per clone")
        map.remove(SectionPos.asLong(1000, 0, 1000))
        assertEquals(1, copiedShards(map, clone), "a remove that misses copies nothing")
        assertEquals("a", clone.get(SectionPos.asLong(5, 3, -7)))
    }

    @Test
    fun columnCellsKeepLightUpdatesLocal() {
        val random = Random(7)
        val edges = listOf(-(1 shl 21), -(1 shl 21) + 1, -5, -4, -1, 0, 1, 3, 4, (1 shl 21) - 2, (1 shl 21) - 1)
        val xs = edges + List(200) { random.nextInt(-(1 shl 21), 1 shl 21) }
        for (x in xs) {
            val z = xs[random.nextInt(xs.size)]
            val y = random.nextInt(-(1 shl 19), 1 shl 19)
            val key = SectionPos.asLong(x, y, z)
            assertEquals(SectionPos.x(key) shr 2, Math.floorDiv(x, 4))
            val column = CopyOnWriteLongObjectOpenHashMap.shardIndex(SectionPos.asLong(x, 0, z))
            assertEquals(column, CopyOnWriteLongObjectOpenHashMap.shardIndex(key), "a column stays in one shard ($x, $y, $z)")
            val neighbourhood = HashSet<Int>()
            for (dx in -1..1) for (dy in -1..1) for (dz in -1..1) {
                neighbourhood.add(CopyOnWriteLongObjectOpenHashMap.shardIndex(SectionPos.offset(key, dx, dy, dz)))
            }
            assertTrue(neighbourhood.size <= 4, "($x, $y, $z) touches ${neighbourhood.size} shards")
        }
        for (key in listOf(Long.MIN_VALUE, Long.MAX_VALUE, 0L, -1L, SectionPos.asLong(-1, -1, -1))) {
            assertTrue(CopyOnWriteLongObjectOpenHashMap.shardIndex(key) in 0 until CopyOnWriteLongObjectOpenHashMap.SHARDS)
        }
    }

    /**
     * The light thread's pattern: one writer mutates the map and publishes clones; readers check every published
     * clone against the fingerprint the writer computed from a plain map at the same moment.
     */
    @Test
    fun publishedClonesReadConsistentlyWhileTheSourceChanges() {
        class Published(val map: Long2ObjectOpenHashMap<Long>, val size: Int, val sum: Long)

        val keys = LongArray(4_096) { SectionPos.asLong(it % 16 - 8, it / 256 - 8, it / 16 % 16 - 8) }
        val map = CopyOnWriteLongObjectOpenHashMap<Long>()
        val published = AtomicReference(Published(map.clone(), 0, 0))
        val done = AtomicBoolean()
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(4)
        try {
            val readers = List(3) {
                pool.submit<Int> {
                    check(start.await(5, TimeUnit.SECONDS))
                    var checks = 0
                    while (!done.get() || checks == 0) {
                        val snapshot = published.get()
                        var size = 0
                        var sum = 0L
                        for (key in keys) {
                            val value = snapshot.map.get(key) ?: continue
                            size++
                            sum += value
                        }
                        check(size == snapshot.size && sum == snapshot.sum) { "lookups: $size/$sum, published ${snapshot.size}/${snapshot.sum}" }
                        var iterated = 0L
                        for (entry in snapshot.map.long2ObjectEntrySet()) iterated += entry.value
                        check(iterated == snapshot.sum && snapshot.map.size == snapshot.size) { "iteration: $iterated" }
                        checks++
                    }
                    checks
                }
            }
            val writer = pool.submit {
                check(start.await(5, TimeUnit.SECONDS))
                val random = Random(3)
                val reference = Long2ObjectOpenHashMap<Long>()
                var sum = 0L
                for (batch in 1..2_000) {
                    repeat(random.nextInt(1, 40)) {
                        val key = keys[random.nextInt(keys.size)]
                        val value = batch.toLong()
                        if (random.nextInt(4) == 0) {
                            val old = reference.remove(key)
                            if (old != null) sum -= old
                            check(map.remove(key) == old) { "writer's map diverged" }
                        } else {
                            val old = reference.put(key, value)
                            if (old != null) sum -= old
                            sum += value
                            check(map.put(key, value) == old) { "writer's map diverged" }
                        }
                    }
                    published.set(Published(map.clone(), reference.size, sum))
                }
            }
            start.countDown()
            writer.get(30, TimeUnit.SECONDS)
            done.set(true)
            for (reader in readers) assertTrue(reader.get(30, TimeUnit.SECONDS) > 0)
        } finally {
            pool.shutdownNow()
        }
    }

    private fun randomKey(random: Random): Long = when (random.nextInt(4)) {
        0 -> random.nextLong()
        else -> SectionPos.asLong(random.nextInt(-12, 12), random.nextInt(-5, 5), random.nextInt(-12, 12))
    }

    /** Shard slots that no longer hold the same map in [a] and [b]. */
    private fun copiedShards(a: Long2ObjectMap<*>, b: Long2ObjectMap<*>): Int {
        val field = CopyOnWriteLongObjectOpenHashMap::class.java.getDeclaredField("shards").apply { isAccessible = true }
        val left = field.get(a) as Array<*>
        val right = field.get(b) as Array<*>
        assertEquals(left.size, right.size)
        return left.indices.count { left[it] !== right[it] }
    }
}
