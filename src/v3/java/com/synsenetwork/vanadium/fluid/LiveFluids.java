package com.synsenetwork.vanadium.fluid;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import org.jspecify.annotations.Nullable;

/** The water and lava of a live level. Never waits for a chunk. */
final class LiveFluids implements FlowHost {
    /** In ticks. For a flow that Minecraft gets back, which was due already. */
    private static final int RETRY_DELAY = 1;

    private final ServerLevel level;
    private FluidMaterials materials = FluidMaterials.ofRegisteredBlocks();

    /** The chunk that was last looked into, because the next block is nearly always in it, too. */
    private @Nullable LevelChunk lastChunk;

    LiveFluids(ServerLevel level) {
        this.level = level;
    }

    @Override
    public FlowRules rules() {
        return new FlowRules(this.materials, this.spreadOf(Fluids.WATER), this.spreadOf(Fluids.LAVA));
    }

    private FlowRules.Spread spreadOf(Fluid fluid) {
        FluidRulesAccess rules = (FluidRulesAccess) fluid;
        return new FlowRules.Spread(rules.vanadium$dropOff(this.level), rules.vanadium$slopeFindDistance(this.level),
                rules.vanadium$canConvertToSource(this.level));
    }

    @Override
    public void reloadMaterials() {
        this.materials = FluidMaterials.ofRegisteredBlocks();
    }

    @Override
    public @Nullable BlockState state(BlockPos pos) {
        if (this.level.isOutsideBuildHeight(pos)) {
            return Blocks.VOID_AIR.defaultBlockState();
        }

        int chunkX = SectionPos.blockToSectionCoord(pos.getX());
        int chunkZ = SectionPos.blockToSectionCoord(pos.getZ());
        LevelChunk chunk = this.lastChunk;
        if (chunk == null || chunk.getPos().x() != chunkX || chunk.getPos().z() != chunkZ) {
            chunk = this.level.getChunkSource().getChunkNow(chunkX, chunkZ);
            this.lastChunk = chunk;
        }
        return chunk == null ? null : chunk.getBlockState(pos);
    }

    @Override
    public void forgetChunks() {
        this.lastChunk = null;
    }

    @Override
    public boolean isTicking(long chunk) {
        return this.level.isPositionTickingWithEntitiesLoaded(chunk);
    }

    @Override
    public boolean isSurrounded(BlockPos pos) {
        int chunkX = SectionPos.blockToSectionCoord(pos.getX());
        int chunkZ = SectionPos.blockToSectionCoord(pos.getZ());
        for (int x = chunkX - 1; x <= chunkX + 1; x++) {
            for (int z = chunkZ - 1; z <= chunkZ + 1; z++) {
                if (this.level.getChunkSource().getChunkNow(x, z) == null) {
                    return false;
                }
            }
        }
        return true;
    }

    /** The end of vanilla's {@code FlowingFluid.tick}, up to the spreading. */
    @Override
    public void change(BlockPos pos, BlockState before, FluidState after) {
        if (after.isEmpty()) {
            this.level.setBlockAndUpdate(pos, Blocks.AIR.defaultBlockState());
            return;
        }

        FluidState fluid = before.getFluidState();
        int delay = ((FluidRulesAccess) fluid.getType()).vanadium$spreadDelay(this.level, pos, fluid, after);
        this.level.setBlockAndUpdate(pos, after.createLegacyBlock());
        this.level.scheduleTick(pos, after.getType(), delay);
    }

    @Override
    public void spread(BlockPos pos, BlockState before, Direction direction, FluidState fluid) {
        ((FluidRulesAccess) fluid.getType()).vanadium$spreadTo(this.level, pos, before, direction, fluid);
    }

    @Override
    public void tick(BlockPos pos, Fluid type) {
        BlockState state = this.level.getBlockState(pos);
        FluidState fluid = state.getFluidState();
        if (fluid.is(type)) {
            fluid.tick(this.level, pos, state);
        }
    }

    @Override
    public long gameTime() {
        return this.level.getGameTime();
    }

    @Override
    public void connect(@Nullable FluidTurns flows) {
        ((FluidTicksAccess) this.level.getFluidTicks()).vanadium$setFlows(flows);
    }

    @Override
    public void schedule(BlockPos pos, Fluid type) {
        this.level.scheduleTick(pos, type, RETRY_DELAY);
        // Not there any more while it unloads, which whoever unloads it allows for.
        LevelChunk chunk = this.level.getChunkSource().getChunkNow(SectionPos.blockToSectionCoord(pos.getX()),
                SectionPos.blockToSectionCoord(pos.getZ()));
        if (chunk != null) {
            chunk.markUnsaved();
        }
    }
}
