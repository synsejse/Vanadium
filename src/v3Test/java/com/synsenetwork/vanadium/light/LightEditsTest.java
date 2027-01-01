package com.synsenetwork.vanadium.light;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class LightEditsTest {
    private final LightEdits edits = new LightEdits();

    @Test
    void aBlockThatChangesTwiceIsThereOnce() {
        BlockPos pos = new BlockPos(-1, -60, 5);
        this.edits.add(pos);
        this.edits.add(pos);

        LightCluster cluster = this.edits.clusters().getFirst();
        assertArrayEquals(new long[] {pos.asLong()}, cluster.blocks());
        assertEquals(Set.of(ChunkPos.pack(-1, 0)), cluster.chunks());
        assertEquals(25, cluster.near().size());
        assertTrue(cluster.near().contains(ChunkPos.pack(-3, 2)));
    }

    /** The first and the last are too far apart, and only the one between them makes them one cluster. */
    @Test
    void chunksWithinReachAreJoinedThroughOthers() {
        this.add(-2, 0);
        this.add(2, 0);
        assertEquals(2, this.edits.clusters().size());

        this.add(0, 1);
        List<LightCluster> clusters = this.edits.clusters();
        assertEquals(1, clusters.size());
        assertEquals(3, clusters.getFirst().chunks().size());
        assertEquals(3, clusters.getFirst().blocks().length);
    }

    @Test
    void threeChunksApartIsOutOfReach() {
        this.add(-1, -1);
        this.add(2, -1);
        List<LightCluster> clusters = this.edits.clusters();
        assertEquals(2, clusters.size());

        this.edits.remove(clusters.getFirst());
        assertEquals(Set.of(ChunkPos.pack(2, -1)), this.edits.clusters().getFirst().chunks());
    }

    @Test
    void onlyWhatIsNearAChunkIsFound() {
        this.add(-2, 2);
        this.add(3, 0);
        LightCluster near = this.edits.near(ChunkPos.pack(0, 0));
        assertNotNull(near);
        assertEquals(Set.of(ChunkPos.pack(-2, 2)), near.chunks());
        assertNull(this.edits.near(ChunkPos.pack(0, 5)));
    }

    /** The hole has been open to the floor at 4, whatever came after that. */
    @Test
    void allHeightsThatTheSkyHasReachedAreKept() {
        BlockPos hole = new BlockPos(-3, 20, 17);
        this.edits.addBarrier(hole, new LightChange(-3, 17, 4, 21));
        this.edits.addBarrier(hole, new LightChange(-3, 17, 9, 30));
        this.edits.addBarrier(hole.east(), null);
        this.edits.add(hole.west());

        LightCluster cluster = this.edits.clusters().getFirst();
        assertEquals(3, cluster.blocks().length);
        assertEquals(2, cluster.barriers().length);
        assertEquals(List.of(new LightChange(-3, 17, 4, 30)), cluster.columns());
    }

    private void add(int chunkX, int chunkZ) {
        this.edits.add(new ChunkPos(chunkX, chunkZ).getMiddleBlockPosition(0));
    }
}
