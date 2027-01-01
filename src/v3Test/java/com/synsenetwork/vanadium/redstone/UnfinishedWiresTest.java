package com.synsenetwork.vanadium.redstone;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.ticks.SavedTick;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Which wires a chunk is saved with, and when it has to be saved without them. */
final class UnfinishedWiresTest {
    private static final BlockPos WIRE = new BlockPos(-1, 60, -17);
    private static final ChunkPos CHUNK = new ChunkPos(-1, -2);

    private final WireWorld world = new WireWorld();
    private final UnfinishedWires unfinished = new UnfinishedWires();

    private List<BlockPos> pack(ChunkPos chunk) {
        List<SavedTick<Block>> packed = new ArrayList<>();
        this.unfinished.pack(chunk.pack(), packed);
        return packed.stream().map(SavedTick::pos).toList();
    }

    private void outdateSaves() {
        this.world.unsaved.clear();
        this.unfinished.outdateSaves(this.world);
    }

    @Test
    void aWireStaysUntilItHasLeftEveryPlace() {
        this.unfinished.add(WIRE.asLong());
        this.unfinished.add(WIRE.asLong());
        this.unfinished.add(WIRE.east().asLong());
        assertEquals(List.of(WIRE), this.pack(CHUNK));

        this.unfinished.remove(WIRE.asLong());
        assertEquals(List.of(WIRE), this.pack(CHUNK));
        this.unfinished.remove(WIRE.asLong());
        assertTrue(this.pack(CHUNK).isEmpty());
        assertFalse(this.unfinished.isEmpty());
        this.unfinished.remove(WIRE.east().asLong());
        assertTrue(this.unfinished.isEmpty());
    }

    @Test
    void onlyAChunkThatWasSavedWithWiresIsSavedAgain() {
        this.unfinished.add(WIRE.asLong());
        this.unfinished.add(WIRE.east().asLong());
        this.pack(CHUNK);
        this.unfinished.remove(WIRE.asLong());
        this.unfinished.remove(WIRE.east().asLong());
        this.outdateSaves();
        assertEquals(Set.of(CHUNK), this.world.unsaved);
        this.outdateSaves();
        assertTrue(this.world.unsaved.isEmpty(), "a chunk is saved again twice");
    }

    /** As when a note ends and its circuit gets a turn. */
    @Test
    void aWireThatMovesOnDoesNotOutdateTheSave() {
        this.unfinished.noteSaved(WIRE.asLong());
        this.unfinished.add(WIRE.asLong());
        this.unfinished.remove(WIRE.asLong());
        this.unfinished.add(WIRE.asLong());
        this.outdateSaves();
        assertTrue(this.world.unsaved.isEmpty());

        this.unfinished.remove(WIRE.asLong());
        this.outdateSaves();
        assertEquals(Set.of(CHUNK), this.world.unsaved);
    }

    @Test
    void removingAllReturnsEachWireOnceAndOutdatesTheSaves() {
        this.unfinished.add(WIRE.asLong());
        this.unfinished.add(WIRE.asLong());
        this.pack(CHUNK);
        assertEquals(List.of(WIRE.asLong()), this.unfinished.removeAll());
        assertTrue(this.unfinished.isEmpty());
        this.outdateSaves();
        assertEquals(Set.of(CHUNK), this.world.unsaved);
    }
}
