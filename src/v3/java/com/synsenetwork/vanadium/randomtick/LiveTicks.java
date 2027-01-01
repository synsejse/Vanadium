package com.synsenetwork.vanadium.randomtick;

import com.synsenetwork.vanadium.streaming.StreamingSectionAccess;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.material.FluidState;

/** The chunks of a live level. Ticks a block as vanilla's {@code ServerLevel.tickChunk} does. Server thread. */
final class LiveTicks implements TickHost<LevelChunk> {
    private final ServerLevel level;
    private final StatesRecorder recorder = new StatesRecorder();

    LiveTicks(ServerLevel level) {
        this.level = level;
    }

    /** What vanilla asks of a chunk in {@code ChunkMap.forEachBlockTickingChunk}, which goes by the entities' range. */
    @Override
    public boolean isTicking(LevelChunk chunk) {
        ChunkPos pos = chunk.getPos();
        ServerChunkCache chunks = this.level.getChunkSource();
        return chunks.getChunkNow(pos.x(), pos.z()) == chunk
                && chunks.chunkMap.getDistanceManager().inEntityTickingRange(pos.pack())
                && chunks.isPositionTicking(pos.pack());
    }

    @Override
    public int sectionCount(LevelChunk chunk) {
        return chunk.getSections().length;
    }

    @Override
    public boolean hasTicking(LevelChunk chunk, int sectionIndex) {
        return chunk.getSection(sectionIndex).isRandomlyTicking();
    }

    @Override
    public int edits(LevelChunk chunk, int sectionIndex) {
        return ((StreamingSectionAccess) chunk.getSection(sectionIndex)).vanadium$edits();
    }

    @Override
    public PackedSection copy(LevelChunk chunk, int sectionIndex) {
        return this.recorder.record(chunk.getSection(sectionIndex).getStates());
    }

    @Override
    public long nextSeed() {
        return this.level.getRandom().nextLong();
    }

    @Override
    public void tickBlock(LevelChunk chunk, int sectionIndex, int position) {
        int x = position & SectionPos.SECTION_MASK;
        int y = position >> 2 * SectionPos.SECTION_BITS;
        int z = position >> SectionPos.SECTION_BITS & SectionPos.SECTION_MASK;
        BlockState state = chunk.getSection(sectionIndex).getBlockState(x, y, z);
        FluidState fluid = state.getFluidState();
        if (!state.isRandomlyTicking() && !fluid.isRandomlyTicking()) {
            return;
        }

        BlockPos pos = chunk.getPos().getBlockAt(x,
                SectionPos.sectionToBlockCoord(chunk.getSectionYFromSectionIndex(sectionIndex), y), z);
        if (state.isRandomlyTicking()) {
            state.randomTick(this.level, pos, this.level.getRandom());
        }
        // Also if the block has just changed, as in vanilla.
        if (fluid.isRandomlyTicking()) {
            fluid.randomTick(this.level, pos, this.level.getRandom());
        }
    }

    @Override
    public void tickPrecipitation(LevelChunk chunk, int column) {
        this.level.tickPrecipitation(chunk.getPos().getBlockAt(column & SectionPos.SECTION_MASK, 0,
                column >> SectionPos.SECTION_BITS));
    }
}
