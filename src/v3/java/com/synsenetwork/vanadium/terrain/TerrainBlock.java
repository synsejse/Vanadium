package com.synsenetwork.vanadium.terrain;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;

/**
 * A block as the simulation sees it. Any thread.
 *
 * @param stateId    vanilla's id of the block state ({@code Block.getId})
 * @param shape      its collision shape at the position it was captured for. Some shapes depend on the position
 *                   (bamboo) or the block entity (moving pistons, shulker boxes), so a block isn't valid elsewhere, and
 *                   those of a block entity have to be captured again when it changes.
 * @param dependence which entities have another collision shape than {@code shape}
 */
public record TerrainBlock(int stateId, CollisionShape shape, ShapeDependence dependence) {
    /** Vanilla registers air first. */
    public static final TerrainBlock AIR = new TerrainBlock(0, CollisionShape.EMPTY, ShapeDependence.NONE);

    /**
     * Captures {@code state} as it would be at {@code pos}, whether or not it is there yet. Server thread; loads
     * nothing.
     */
    public static TerrainBlock capture(ServerLevel level, LevelChunk chunk, BlockPos pos, BlockState state) {
        return TerrainCapture.of(level, chunk).block(pos, state);
    }

    /** Whether no entity collides with it. */
    public boolean isCollisionFree() {
        return this.shape.isEmpty() && this.dependence == ShapeDependence.NONE;
    }
}
