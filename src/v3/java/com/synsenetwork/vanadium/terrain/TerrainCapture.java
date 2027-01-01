package com.synsenetwork.vanadium.terrain;

import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.shapes.EntityCollisionContext;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jspecify.annotations.Nullable;

import java.util.IdentityHashMap;
import java.util.Map;
import java.util.function.Function;

/** Copies blocks and their collision shapes out of the live world. One per capture, on the server thread. */
final class TerrainCapture {
    private final BlockGetter world;
    private final ContextProbe context = new ContextProbe();

    /** @param world where shapes find their block entities and neighbours */
    TerrainCapture(BlockGetter world) {
        this.world = world;
    }

    static TerrainCapture of(ServerLevel level, LevelChunk chunk) {
        if (!level.getServer().isSameThread()) {
            throw new IllegalStateException("Terrain is captured on the server thread, not on "
                    + Thread.currentThread().getName());
        }
        if (chunk.getLevel() != level) {
            throw new IllegalArgumentException("Chunk " + chunk.getPos() + " belongs to another level");
        }
        return new TerrainCapture(new LoadedBlocks(level, chunk));
    }

    /** Asks the world for each block. Only a debug world needs that, whose blocks are not in its sections. */
    TerrainSection section(int sectionX, int sectionY, int sectionZ) {
        return this.eachBlock(sectionX, sectionY, sectionZ, this.world::getBlockState);
    }

    /** @param states the section's own, which the world has at these coordinates */
    TerrainSection section(int sectionX, int sectionY, int sectionZ, PalettedContainer<BlockState> states) {
        int bits = states.bitsPerEntry();
        if (bits > 0 && bits <= PackedBlocks.MAX_BITS) {
            return TerrainSection.fillPages(sectionX, sectionY, sectionZ, PackedBlocks.of(states, this::block));
        }

        if (bits == 0) {
            BlockState state = states.get(0, 0, 0);
            if (!state.getBlock().hasDynamicShape()) {
                BlockPos origin = SectionPos.of(sectionX, sectionY, sectionZ).origin();
                return TerrainSection.uniform(sectionX, sectionY, sectionZ, this.block(origin, state));
            }
        }
        return this.eachBlock(sectionX, sectionY, sectionZ, pos -> states.get(SectionPos.sectionRelative(pos.getX()),
                SectionPos.sectionRelative(pos.getY()), SectionPos.sectionRelative(pos.getZ())));
    }

    private TerrainSection eachBlock(int sectionX, int sectionY, int sectionZ, Function<BlockPos, BlockState> states) {
        // The blocks whose shape is the same everywhere.
        Map<BlockState, TerrainBlock> fixed = new IdentityHashMap<>();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        return TerrainSection.fill(sectionX, sectionY, sectionZ, (blockX, blockY, blockZ) -> {
            BlockState state = states.apply(pos.set(blockX, blockY, blockZ));
            TerrainBlock known = fixed.get(state);
            if (known != null) {
                return known;
            }

            TerrainBlock block = this.block(pos, state);
            if (!state.getBlock().hasDynamicShape()) {
                fixed.put(state, block);
            }
            return block;
        });
    }

    TerrainBlock block(BlockPos pos, BlockState state) {
        this.context.askedForEntity = false;
        VoxelShape shape = state.getCollisionShape(this.world, pos, this.context);
        ShapeDependence dependence = ShapeDependence.NONE;
        if (this.context.askedForEntity) {
            dependence = state.getBlock() instanceof LiquidBlock
                    ? ShapeDependence.FLUID_WALKERS
                    : ShapeDependence.ANY_ENTITY;
        }
        return new TerrainBlock(Block.getId(state), CollisionShape.of(shape), dependence);
    }

    /**
     * The captured chunk and its loaded neighbours. A chunk that isn't loaded is air, as it is to vanilla's collisions.
     * It asks the captured chunk itself, which the level may not know yet while it loads.
     */
    private record LoadedBlocks(ServerLevel level, LevelChunk chunk) implements BlockGetter {
        private @Nullable LevelChunk chunkAt(BlockPos pos) {
            int chunkX = SectionPos.blockToSectionCoord(pos.getX());
            int chunkZ = SectionPos.blockToSectionCoord(pos.getZ());
            if (chunkX == this.chunk.getPos().x() && chunkZ == this.chunk.getPos().z()) {
                return this.chunk;
            }
            return this.level.getChunkSource().getChunkNow(chunkX, chunkZ);
        }

        @Override
        public @Nullable BlockEntity getBlockEntity(BlockPos pos) {
            LevelChunk at = this.chunkAt(pos);
            return at == null ? null : at.getBlockEntity(pos);
        }

        @Override
        public BlockState getBlockState(BlockPos pos) {
            LevelChunk at = this.chunkAt(pos);
            return at == null ? Blocks.AIR.defaultBlockState() : at.getBlockState(pos);
        }

        @Override
        public FluidState getFluidState(BlockPos pos) {
            return this.getBlockState(pos).getFluidState();
        }

        @Override
        public int getHeight() {
            return this.chunk.getHeight();
        }

        @Override
        public int getMinY() {
            return this.chunk.getMinY();
        }
    }

    /**
     * Gives the answers of vanilla's {@code CollisionContext.empty()} and notes whether a shape asked for something
     * that differs between entities.
     */
    private static final class ContextProbe extends EntityCollisionContext {
        private boolean askedForEntity;

        private ContextProbe() {
            super(false, false, -Double.MAX_VALUE, ItemStack.EMPTY, false, null);
        }

        @Override
        public @Nullable Entity getEntity() {
            this.askedForEntity = true;
            return null;
        }

        @Override
        public boolean isDescending() {
            this.askedForEntity = true;
            return false;
        }

        @Override
        public boolean isAbove(VoxelShape shape, BlockPos pos, boolean defaultValue) {
            this.askedForEntity = true;
            return defaultValue;
        }

        @Override
        public boolean isHoldingItem(Item item) {
            this.askedForEntity = true;
            return false;
        }

        @Override
        public boolean canStandOnFluid(FluidState fluidStateAbove, FluidState fluid) {
            this.askedForEntity = true;
            return false;
        }
    }
}
