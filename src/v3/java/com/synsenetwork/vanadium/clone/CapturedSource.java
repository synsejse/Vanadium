package com.synsenetwork.vanadium.clone;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.pattern.BlockInWorld;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.ticks.LevelChunkTicks;
import net.minecraft.world.ticks.ScheduledTick;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

/**
 * The source of a {@code /clone} at one moment. Copies whole sections, which takes far less time than a look at each of
 * their blocks. Block entities are saved as vanilla's command does it: a container that has not been opened keeps its
 * loot table, and nobody rolls it. Server thread.
 */
final class CapturedSource {
    /** What a block entity holds, apart from its position. */
    record Contents(CompoundTag tag, DataComponentMap components) {
    }

    /** A position for the command's filter. Its block entity, if it had one, was asked about during the capture. */
    private static final class CapturedBlock extends BlockInWorld {
        private final BlockState state;

        CapturedBlock(ServerLevel level, BlockPos pos, BlockState state) {
            super(level, pos, false);
            this.state = state;
        }

        @Override
        public BlockState getState() {
            return this.state;
        }

        @Override
        public @Nullable BlockEntity getEntity() {
            return null;
        }
    }

    private final ServerLevel level;
    private final BoundingBox region;
    private final Predicate<BlockInWorld> filter;

    /** By packed section position. */
    private final Long2ObjectMap<PalettedContainer<BlockState>> sections = new Long2ObjectOpenHashMap<>();

    /** By packed position. */
    private final Long2ObjectMap<Contents> contents = new Long2ObjectOpenHashMap<>();

    /** Packed positions with block entities that the filter leaves out. */
    private final LongSet leftOut = new LongOpenHashSet();

    private final List<ScheduledTick<Block>> ticks = new ArrayList<>();

    CapturedSource(ServerLevel level, BoundingBox region, Predicate<BlockInWorld> filter) {
        this.level = level;
        this.region = region;
        this.filter = filter;
    }

    /** Has to be called for each chunk of the source, all in one visit. */
    void add(LevelChunk chunk, ProblemReporter reporter) {
        int lastSection = SectionPos.blockToSectionCoord(this.region.maxY());
        for (int y = SectionPos.blockToSectionCoord(this.region.minY()); y <= lastSection; y++) {
            this.sections.put(SectionPos.asLong(chunk.getPos().x(), y, chunk.getPos().z()),
                    chunk.getSection(chunk.getSectionIndexFromSectionY(y)).getStates().copy());
        }

        for (BlockPos pos : chunk.getBlockEntitiesPos()) {
            BlockEntity entity = this.region.isInside(pos) ? this.level.getBlockEntity(pos) : null;
            if (entity != null) {
                this.addEntity(pos, entity, reporter);
            }
        }

        LevelChunkTicks<Block> scheduled = (LevelChunkTicks<Block>) chunk.getBlockTicks();
        scheduled.getAll().filter(tick -> this.region.isInside(tick.pos())).forEach(this.ticks::add);
    }

    private void addEntity(BlockPos pos, BlockEntity entity, ProblemReporter reporter) {
        if (!this.filter.test(new BlockInWorld(this.level, pos, false))) {
            this.leftOut.add(pos.asLong());
            return;
        }

        TagValueOutput output = TagValueOutput.createWithContext(reporter.forChild(entity.problemPath()),
                this.level.registryAccess());
        entity.saveCustomOnly(output);
        this.contents.put(pos.asLong(), new Contents(output.buildResult(), entity.components()));
    }

    BlockState stateAt(BlockPos pos) {
        return this.sections.get(SectionPos.asLong(pos)).get(SectionPos.sectionRelative(pos.getX()),
                SectionPos.sectionRelative(pos.getY()), SectionPos.sectionRelative(pos.getZ()));
    }

    /** Null if there was no block entity, or the filter leaves it out. */
    @Nullable Contents contentsAt(BlockPos pos) {
        return this.contents.get(pos.asLong());
    }

    /** Null if the filter leaves the position out. */
    CloneOrder.@Nullable Kind kindOf(BlockPos pos) {
        long key = pos.asLong();
        if (this.contents.containsKey(key)) {
            return CloneOrder.Kind.BLOCK_ENTITY;
        }

        BlockState state = this.stateAt(pos);
        if (this.leftOut.contains(key) || !this.filter.test(new CapturedBlock(this.level, pos, state))) {
            return null;
        }
        return state.isSolidRender() || state.isCollisionShapeFullBlock(EmptyBlockGetter.INSTANCE, pos)
                ? CloneOrder.Kind.SOLID : CloneOrder.Kind.OTHER;
    }

    /** At their positions in the source, in no particular order. */
    List<ScheduledTick<Block>> ticks() {
        return this.ticks;
    }
}
