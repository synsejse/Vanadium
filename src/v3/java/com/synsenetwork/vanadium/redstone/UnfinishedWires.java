package com.synsenetwork.vanadium.redstone;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.ticks.SavedTick;
import net.minecraft.world.ticks.TickPriority;

import java.util.List;

/**
 * The wires of a level whose update isn't done, by chunk, and which chunks have some in their save. So a save only
 * looks at the wires of its own chunk, and a chunk is noticed when its last one is done. Server thread.
 */
final class UnfinishedWires {
    /** Most chunks have few at a time, and lose them within a few pumps. */
    private static final int EXPECTED_WIRES = 4;

    /**
     * By packed chunk and then by packed position, in how many places a wire is: noted, waiting for terrain, and a
     * seed of each circuit that is on its way. Has only chunks and wires that are in one.
     */
    private final Long2ObjectOpenHashMap<Long2IntOpenHashMap> chunks = new Long2ObjectOpenHashMap<>();

    /** Packed positions of the chunks that have unfinished updates in the save. */
    private final LongOpenHashSet savedChunks = new LongOpenHashSet();

    /** Those of {@link #savedChunks} that had no wire left at some time since {@link #outdateSaves}. */
    private final LongArrayList emptied = new LongArrayList();

    boolean isEmpty() {
        return this.chunks.isEmpty();
    }

    /** Each call needs a {@link #remove} of its own. */
    void add(long wire) {
        long chunk = WireTerrain.chunkOf(wire);
        Long2IntOpenHashMap wires = this.chunks.get(chunk);
        if (wires == null) {
            wires = new Long2IntOpenHashMap(EXPECTED_WIRES);
            this.chunks.put(chunk, wires);
        }
        wires.addTo(wire, 1);
    }

    void remove(long wire) {
        long chunk = WireTerrain.chunkOf(wire);
        Long2IntOpenHashMap wires = this.chunks.get(chunk);
        if (wires.addTo(wire, -1) > 1) {
            return;
        }

        wires.remove(wire);
        if (wires.isEmpty()) {
            this.chunks.remove(chunk);
            this.noteEmptied(chunk);
        }
    }

    private void noteEmptied(long chunk) {
        if (this.savedChunks.contains(chunk)) {
            this.emptied.add(chunk);
        }
    }

    /** Removes all wires, and returns each of them once. */
    LongArrayList removeAll() {
        LongArrayList removed = new LongArrayList();
        for (Long2ObjectMap.Entry<Long2IntOpenHashMap> chunk : this.chunks.long2ObjectEntrySet()) {
            removed.addAll(chunk.getValue().keySet());
            this.noteEmptied(chunk.getLongKey());
        }
        this.chunks.clear();
        return removed;
    }

    /** Adds each of the chunk's wires once to the ticks that are about to be saved with it. */
    void pack(long chunk, List<SavedTick<Block>> packed) {
        Long2IntOpenHashMap wires = this.chunks.get(chunk);
        if (wires == null) {
            return;
        }

        for (LongIterator positions = wires.keySet().iterator(); positions.hasNext(); ) {
            packed.add(new SavedTick<>(Blocks.REDSTONE_WIRE, BlockPos.of(positions.nextLong()), 1,
                    TickPriority.NORMAL));
        }
        this.savedChunks.add(chunk);
    }

    /** For a wire that was read from its chunk's save, before it is {@linkplain #add added}. */
    void noteSaved(long wire) {
        this.savedChunks.add(WireTerrain.chunkOf(wire));
    }

    /** Has the chunks saved again whose updates in the save are done, which may have changed nothing else there. */
    void outdateSaves(WireHost host) {
        for (int i = 0; i < this.emptied.size(); i++) {
            long chunk = this.emptied.getLong(i);
            // A wire only leaves one place before it gets to the next, so the chunk can have some again.
            if (!this.chunks.containsKey(chunk) && this.savedChunks.remove(chunk)) {
                host.markUnsaved(chunk);
            }
        }
        this.emptied.clear();
    }
}
