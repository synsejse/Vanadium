package com.synsenetwork.vanadium.mob;

import com.synsenetwork.vanadium.terrain.TerrainBlock;
import com.synsenetwork.vanadium.terrain.TerrainSection;
import com.synsenetwork.vanadium.terrain.TerrainView;
import net.minecraft.core.SectionPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import org.jspecify.annotations.Nullable;

/**
 * Which blocks a {@link MobMotion} can move a body on and through, by block state id, so that a worker asks no block.
 * The others do something to what touches them that only vanilla knows: fluids, ladders, blocks that hurt or hold fast,
 * and those that slow down or bounce. Any thread.
 */
final class GroundTable {
    /** In place of the friction. No block has so little. */
    private static final float UNSUPPORTED = 0.0F;

    /** Overlaps with blocks up to this size don't count as touching them. */
    static final double TOUCH_TOLERANCE = 1.0E-5;

    /** What the blocks are that a box touches. */
    enum Support {
        SUPPORTED,
        UNSUPPORTED,
        /** Some of it is missing terrain. */
        MISSING
    }

    private final float[] friction;

    /** @param friction by block state id, 0 for what isn't supported; the table keeps it */
    GroundTable(float[] friction) {
        this.friction = friction;
    }

    /** Of all registered blocks, with the tags as they are. Server thread, once the data packs are loaded. */
    static GroundTable ofRegisteredBlocks() {
        float[] friction = new float[Block.BLOCK_STATE_REGISTRY.size()];
        for (int id = 0; id < friction.length; id++) {
            BlockState state = Block.stateById(id);
            friction[id] = isOrdinary(state) ? state.getBlock().getFriction() : UNSUPPORTED;
        }
        return new GroundTable(friction);
    }

    private static boolean isOrdinary(BlockState state) {
        Block block = state.getBlock();
        if (!state.getFluidState().isEmpty() || block.getSpeedFactor() != 1.0F || block.getJumpFactor() != 1.0F
                || block.getBounceRestitution() != 0.0F) {
            return false;
        }

        // An open trapdoor over a ladder is climbed too. Crystal blocks chime under every step.
        if (state.is(BlockTags.CLIMBABLE) || block instanceof TrapDoorBlock
                || state.is(BlockTags.CRYSTAL_SOUND_BLOCKS)) {
            return false;
        }

        boolean holdsFast = state.is(Blocks.COBWEB) || state.is(Blocks.POWDER_SNOW)
                || state.is(Blocks.SWEET_BERRY_BUSH);
        boolean hurts = state.is(BlockTags.FIRE) || state.is(BlockTags.CAMPFIRES) || state.is(Blocks.CACTUS)
                || state.is(Blocks.MAGMA_BLOCK) || state.is(Blocks.WITHER_ROSE) || state.is(BlockTags.SPELEOTHEMS);
        return !holdsFast && !hurts;
    }

    boolean isSupported(int stateId) {
        return this.friction[stateId] != UNSUPPORTED;
    }

    /** Vanilla's friction of a supported block: 0.6 for most, more for ice. */
    float friction(int stateId) {
        return this.friction[stateId];
    }

    /** Whether the table supports all blocks that the box is in and, if it stands, on. */
    Support support(TerrainView terrain, AABB box, boolean onGround) {
        int firstY = Mth.floor(box.minY + TOUCH_TOLERANCE);
        int supportY = onGround ? Mth.floor(box.minY - TOUCH_TOLERANCE) : firstY;
        for (int y = supportY; y <= Mth.floor(box.maxY - TOUCH_TOLERANCE); y++) {
            for (int x = Mth.floor(box.minX + TOUCH_TOLERANCE); x <= Mth.floor(box.maxX - TOUCH_TOLERANCE); x++) {
                for (int z = Mth.floor(box.minZ + TOUCH_TOLERANCE); z <= Mth.floor(box.maxZ - TOUCH_TOLERANCE); z++) {
                    TerrainBlock block = block(terrain, x, y, z);
                    if (block == null) {
                        return Support.MISSING;
                    }
                    // Beside the block that holds the body there may be water, which it doesn't touch.
                    if ((y >= firstY || !block.shape().isEmpty()) && !this.isSupported(block.stateId())) {
                        return Support.UNSUPPORTED;
                    }
                }
            }
        }
        return Support.SUPPORTED;
    }

    /** The block at block coordinates, or null if its section is missing. */
    static @Nullable TerrainBlock block(TerrainView terrain, int x, int y, int z) {
        TerrainSection section = terrain.section(SectionPos.blockToSectionCoord(x), SectionPos.blockToSectionCoord(y),
                SectionPos.blockToSectionCoord(z));
        return section == null ? null : section.block(x, y, z);
    }
}
