package com.synsenetwork.vanadium.decoration;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class OreVeinTest {
    private static final int SEEDS = 200;

    /** The largest that a data pack can ask for. */
    private static final int MAX_SIZE = 64;

    /** To each side of the origin, more than any vein reaches. */
    private static final int WIDE = 40;

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static Set<BlockPos> blocksIn(OreVein vein, BlockPos min, BlockPos max) {
        Set<BlockPos> blocks = new HashSet<>();
        vein.forEachIn(min.getX(), min.getY(), min.getZ(), max.getX(), max.getY(), max.getZ(), (x, y, z) ->
                assertTrue(blocks.add(new BlockPos(x, y, z)), "a block comes twice"));
        return blocks;
    }

    private static Set<BlockPos> blocksAround(OreVein vein, BlockPos origin) {
        return blocksIn(vein, origin.offset(-WIDE, -WIDE, -WIDE), origin.offset(WIDE, WIDE, WIDE));
    }

    /** A chunk looks no further than its neighbours for veins. */
    @Test
    void noVeinReachesPastTheNextChunk() {
        for (int size = 0; size <= MAX_SIZE; size++) {
            assertTrue(OreVein.reach(size) <= OreVein.MAX_REACH, "a vein of size " + size);
        }
    }

    /** At a corner of four chunks, on both sides of zero and away from it. */
    @Test
    void thePartsInFourChunksMakeTheWholeVein() {
        for (BlockPos origin : new BlockPos[] {new BlockPos(0, 0, 0), new BlockPos(-16, -33, -16),
                new BlockPos(-17, 15, 31), new BlockPos(4096, 64, -4096)}) {
            int borderX = Math.floorDiv(origin.getX() + 8, 16) * 16;
            int borderZ = Math.floorDiv(origin.getZ() + 8, 16) * 16;
            for (long seed = 0; seed < SEEDS; seed++) {
                OreVein vein = new OreVein(origin, MAX_SIZE, seed);
                Set<BlockPos> parts = new HashSet<>();
                int size = 0;
                // Two chunks to each side hold everything that is in reach.
                for (int x = borderX - 32; x < borderX + 32; x += 16) {
                    for (int z = borderZ - 32; z < borderZ + 32; z += 16) {
                        Set<BlockPos> part = blocksIn(vein, new BlockPos(x, -64, z), new BlockPos(x + 15, 319, z + 15));
                        size += part.size();
                        parts.addAll(part);
                    }
                }

                assertEquals(blocksAround(vein, origin), parts);
                assertEquals(parts.size(), size, "two chunks have the same block");
            }
        }
    }

    @Test
    void onlyTheSeedDecides() {
        BlockPos origin = new BlockPos(-5, 12, 9);
        Set<BlockPos> first = blocksAround(new OreVein(origin, 33, 1), origin);
        assertFalse(first.isEmpty());
        assertEquals(first, blocksAround(new OreVein(origin, 33, 1), origin));
        assertNotEquals(first, blocksAround(new OreVein(origin, 33, 2), origin));
    }

    @Test
    void aVeinWithoutSizeHasNoBlocks() {
        assertTrue(blocksAround(new OreVein(BlockPos.ZERO, 0, 1), BlockPos.ZERO).isEmpty());
    }
}
