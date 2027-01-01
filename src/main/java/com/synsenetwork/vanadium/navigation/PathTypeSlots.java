package com.synsenetwork.vanadium.navigation;

import it.unimi.dsi.fastutil.HashCommon;
import net.minecraft.world.level.pathfinder.PathType;
import org.jspecify.annotations.Nullable;

import java.util.concurrent.atomic.AtomicLongArray;

/**
 * The level-wide path type cache ({@code PathTypeCacheMixin}), read and written by every pathfinding mob on every
 * worker without a lock. Vanilla's index is the low bits of {@code HashCommon.mix(key)}, and {@code mix} is a
 * bijection, so the slot index plus the hash's remaining high bits identify the position exactly. Each slot is one
 * long: those high bits, with the type's ordinal + 1 in the low bits the index already implies (0 = empty). A slot is
 * read and written as one atomic word, so a reader sees a whole entry or a miss, and a store allocates nothing. A lost
 * race only costs a recomputation.
 */
public final class PathTypeSlots {
    static final int SIZE = 4096;
    private static final int MASK = SIZE - 1;

    /** The hash bits a slot stores: all but the index bits. */
    private static final long HIGH = -SIZE;

    private static final PathType[] TYPES = PathType.values();

    private final AtomicLongArray slots = new AtomicLongArray(SIZE);

    public PathTypeSlots() {
        if (TYPES.length >= MASK) {
            throw new IllegalStateException(TYPES.length + " path types do not fit in a slot's low bits");
        }
    }

    /** The cached type of {@code key} (a packed block position), or null. */
    public @Nullable PathType get(long key) {
        long hash = HashCommon.mix(key);
        long slot = this.slots.getOpaque((int) hash & MASK);
        return holds(slot, hash) ? TYPES[(int) (slot & MASK) - 1] : null;
    }

    public void put(long key, PathType type) {
        long hash = HashCommon.mix(key);
        this.slots.setOpaque((int) hash & MASK, (hash & HIGH) | (type.ordinal() + 1));
    }

    /** Clears {@code key}'s entry if its slot still holds it; an entry for another key in that slot stays. */
    public void invalidate(long key) {
        long hash = HashCommon.mix(key);
        int index = (int) hash & MASK;
        long slot = this.slots.getOpaque(index);
        if (holds(slot, hash)) {
            this.slots.compareAndSet(index, slot, 0);
        }
    }

    private static boolean holds(long slot, long hash) {
        return slot != 0 && ((slot ^ hash) & HIGH) == 0;
    }
}
