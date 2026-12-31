package com.synsenetwork.vanadium.collections;

import it.unimi.dsi.fastutil.HashCommon;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import org.jspecify.annotations.Nullable;

import java.util.Arrays;

/**
 * Stand-in for the light engines' section maps ({@code DataLayerStorageMap.map}, typed {@link Long2ObjectOpenHashMap})
 * whose {@link #clone} shares structure. Each light batch that changed a section publishes a clone of the whole
 * updating map as the readable snapshot; vanilla's {@code clone} copied every entry, a few MB per world and batch on
 * the light thread (24% of sampled allocation in the 9ddf48f mixed bench, 2026-12-03). Here keys hash by column cell
 * into {@link #SHARDS} plain maps, a clone copies only the shard table, and either side copies a shared shard before
 * its first write to it, so a batch costs the table plus the shards it touched. Synthetic, 2026-12-03: with 260k
 * sections a vanilla clone allocated 8 MiB, this one 9 KiB plus 50-70 KiB per updated 3x3x3 neighbourhood.
 *
 * <p>Writes are no more thread-safe than vanilla's (one writer per map, the light engine's thread). A shard reachable
 * from more than one map is never written again by any of them, so a clone published through a volatile field (or any
 * other safe publication) can be read from every thread while its source keeps changing.
 *
 * <p>It has the methods that vanilla calls on that field. The superclass's own table is taken away, so that any other
 * method fails instead of finding the map empty.
 */
public final class CopyOnWriteLongObjectOpenHashMap<V> extends Long2ObjectOpenHashMap<V> {
    /** A power of two; a clone copies one table slot per shard. */
    static final int SHARDS = 1024;

    /** Cells of 4x4 section columns: a block's 3x3x3 neighbourhood of sections spans at most four cells. */
    private static final int CELL_BITS = 2;

    private final @Nullable Long2ObjectOpenHashMap<V>[] shards;

    /** Shards only this map references, written in place; a clone clears it on both sides. */
    private final boolean[] owned = new boolean[SHARDS];

    @SuppressWarnings("unchecked")
    public CopyOnWriteLongObjectOpenHashMap() {
        this((Long2ObjectOpenHashMap<V>[]) new Long2ObjectOpenHashMap<?>[SHARDS], 0);
    }

    private CopyOnWriteLongObjectOpenHashMap(@Nullable Long2ObjectOpenHashMap<V>[] shards, int size) {
        super(0);
        this.shards = shards;
        this.size = size;

        this.key = null;
        this.value = null;
        // Fastutil keeps key 0 apart, and looks into the table for it only if this says that it is there.
        this.containsNullKey = true;
    }

    /**
     * Packed {@code SectionPos} keys hold x in bits 42..63 and z in bits 20..41 (both signed), y in bits 0..19; the
     * arithmetic shifts floor negative coordinates. Every key, packed position or not, maps to some shard.
     */
    static int shardIndex(long key) {
        long cellX = key >> (42 + CELL_BITS);
        long cellZ = (key << 22) >> (42 + CELL_BITS);
        return (int) HashCommon.mix((cellX << 32) ^ cellZ) & (SHARDS - 1);
    }

    @Override
    public @Nullable V get(long key) {
        Long2ObjectOpenHashMap<V> shard = this.shards[shardIndex(key)];
        return shard != null ? shard.get(key) : null;
    }

    @Override
    public boolean containsKey(long key) {
        return this.get(key) != null;
    }

    @Override
    public @Nullable V put(long key, V value) {
        V previous = this.writable(shardIndex(key)).put(key, value);
        if (previous == null) {
            this.size++;
        }
        return previous;
    }

    @Override
    public @Nullable V remove(long key) {
        // A miss must not copy a shared shard.
        if (!this.containsKey(key)) {
            return null;
        }

        this.size--;
        return this.writable(shardIndex(key)).remove(key);
    }

    /** Shares every shard with the copy; both sides copy a shard before writing it again. */
    @Override
    public CopyOnWriteLongObjectOpenHashMap<V> clone() {
        Arrays.fill(this.owned, false);
        return new CopyOnWriteLongObjectOpenHashMap<>(this.shards.clone(), this.size);
    }

    private Long2ObjectOpenHashMap<V> writable(int index) {
        Long2ObjectOpenHashMap<V> shard = this.shards[index];
        if (shard != null && this.owned[index]) {
            return shard;
        }

        Long2ObjectOpenHashMap<V> copy = shard == null ? new Long2ObjectOpenHashMap<>() : shard.clone();
        this.shards[index] = copy;
        this.owned[index] = true;
        return copy;
    }
}
