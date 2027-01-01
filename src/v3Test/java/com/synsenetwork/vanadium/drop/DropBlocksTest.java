package com.synsenetwork.vanadium.drop;

import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class DropBlocksTest {
    /** Made before any test changes a tag. */
    private final DropBlocks untagged = DropTerrain.BLOCKS;

    private final int stone = Block.getId(Blocks.STONE.defaultBlockState());

    @Test
    void aBlockThatBreaksFallsIsNotInert() {
        assertTrue(this.untagged.isInert(this.stone));
        try (TaggedBlock _ = new TaggedBlock(Blocks.STONE, BlockTags.FALL_DAMAGE_RESETTING)) {
            assertFalse(DropBlocks.ofRegisteredBlocks().isInert(this.stone));
            assertTrue(this.untagged.isInert(this.stone), "a turn under way sees other blocks than it began with");
        }
        assertTrue(DropBlocks.ofRegisteredBlocks().isInert(this.stone));
    }

    @Test
    void fencesAndWallsAreTallByTheirTags() {
        assertFalse(this.untagged.isTall(this.stone));
        try (TaggedBlock _ = new TaggedBlock(Blocks.STONE, BlockTags.FENCES)) {
            assertTrue(DropBlocks.ofRegisteredBlocks().isTall(this.stone));
        }
        try (TaggedBlock _ = new TaggedBlock(Blocks.STONE, BlockTags.WALLS)) {
            assertTrue(DropBlocks.ofRegisteredBlocks().isTall(this.stone));
        }
    }

    @Test
    void blocksThatDoSomethingByTheirClassAreNotInert() {
        for (Block block : new Block[] {Blocks.COBWEB, Blocks.MAGMA_BLOCK, Blocks.STONE_PRESSURE_PLATE}) {
            assertFalse(this.untagged.isInert(Block.getId(block.defaultBlockState())), block::toString);
        }
        assertTrue(this.untagged.isInert(Block.getId(Blocks.AIR.defaultBlockState())));
    }
}
