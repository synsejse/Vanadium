package com.synsenetwork.vanadium.redstone;

import it.unimi.dsi.fastutil.longs.Long2IntLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;

/**
 * Wires to look at, by packed position, each with the refusals of its circuits. The chunks take turns and a chunk's
 * oldest wire comes first, so a large contraption doesn't hold up the dust of other chunks. Server thread.
 */
final class NotedWires {
    /** Most chunks have few at a time, and lose them in the next pump. */
    private static final int EXPECTED_WIRES = 4;

    /** By packed chunk, the next one first. Has only those with wires. */
    private final Long2ObjectLinkedOpenHashMap<Long2IntLinkedOpenHashMap> chunks = new Long2ObjectLinkedOpenHashMap<>();

    /** How many wires are in {@link #chunks}. */
    private int size;

    int size() {
        return this.size;
    }

    boolean isEmpty() {
        return this.size == 0;
    }

    boolean contains(long wire) {
        Long2IntLinkedOpenHashMap wires = this.chunks.get(WireTerrain.chunkOf(wire));
        return wires != null && wires.containsKey(wire);
    }

    /** Returns false if the wire is noted already. It keeps its place then, and the higher number of refusals. */
    boolean add(long wire, int refusals) {
        long chunk = WireTerrain.chunkOf(wire);
        Long2IntLinkedOpenHashMap wires = this.chunks.get(chunk);
        if (wires == null) {
            wires = new Long2IntLinkedOpenHashMap(EXPECTED_WIRES);
            this.chunks.put(chunk, wires);
        }
        if (wires.containsKey(wire)) {
            wires.put(wire, Math.max(wires.get(wire), refusals));
            return false;
        }

        wires.put(wire, refusals);
        this.size++;
        return true;
    }

    /** The wire whose turn it is. It stays noted, and its chunk is the last one from now on. */
    long next() {
        return this.chunks.getAndMoveToLast(this.chunks.firstLongKey()).firstLongKey();
    }

    /** Returns the refusals of a wire that {@linkplain #contains is noted}. */
    int remove(long wire) {
        long chunk = WireTerrain.chunkOf(wire);
        Long2IntLinkedOpenHashMap wires = this.chunks.get(chunk);
        int refusals = wires.remove(wire);
        this.size--;
        if (wires.isEmpty()) {
            this.chunks.remove(chunk);
        }
        return refusals;
    }

    void clear() {
        this.chunks.clear();
        this.size = 0;
    }
}
