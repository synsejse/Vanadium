package com.synsenetwork.vanadium.spawning;

import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.SlabType;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The table of the real blocks. */
final class SpawnMaterialsTest {
    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static final SpawnMaterials MATERIALS = SpawnMaterials.ofRegisteredBlocks();

    private static boolean isGround(BlockState state) {
        return MATERIALS.isGround(Block.getId(state));
    }

    private static boolean isOpen(BlockState state) {
        return MATERIALS.isOpen(Block.getId(state));
    }

    @Test
    void groundIsWhatSomeMonsterSpawnsOn() {
        assertTrue(isGround(Blocks.STONE.defaultBlockState()));
        assertTrue(isGround(Blocks.END_STONE.defaultBlockState()));
        assertTrue(isGround(Blocks.STONE_SLAB.defaultBlockState().setValue(SlabBlock.TYPE, SlabType.TOP)));
        // Only for what fire doesn't hurt, which the host finds out.
        assertTrue(isGround(Blocks.MAGMA_BLOCK.defaultBlockState()));

        assertFalse(isGround(Blocks.STONE_SLAB.defaultBlockState().setValue(SlabBlock.TYPE, SlabType.BOTTOM)));
        assertFalse(isGround(Blocks.GLASS.defaultBlockState()));
        assertFalse(isGround(Blocks.WATER.defaultBlockState()));
        assertFalse(isGround(Blocks.AIR.defaultBlockState()));
    }

    @Test
    void openIsWhatAMonsterFitsInto() {
        assertTrue(isOpen(Blocks.AIR.defaultBlockState()));
        assertTrue(isOpen(Blocks.SHORT_GRASS.defaultBlockState()));
        // Vanilla refuses them by a tag, which a reload can change, so the host asks.
        assertTrue(isOpen(Blocks.RAIL.defaultBlockState()));

        assertFalse(isOpen(Blocks.STONE.defaultBlockState()));
        assertFalse(isOpen(Blocks.WATER.defaultBlockState()));
        assertFalse(isOpen(Blocks.REDSTONE_TORCH.defaultBlockState()));
    }
}
