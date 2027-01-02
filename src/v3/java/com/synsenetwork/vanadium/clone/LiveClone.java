package com.synsenetwork.vanadium.clone;

import com.mojang.logging.LogUtils;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.pattern.BlockInWorld;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.ticks.ScheduledTick;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Predicate;

/**
 * The edits of one {@code /clone} in a live level. Together they do to a block what {@code CloneCommands.clone} does,
 * but its own replacement is one step and its effects on others are later ones. Server thread.
 */
final class LiveClone implements CloneHost {
    private static final Logger LOGGER = LogUtils.getLogger();

    /** Keeps the chunks for fifteen seconds, as a wide box comes back to them in each row. Nothing in them ticks. */
    private static final TicketType TERRAIN = new TicketType(300, TicketType.FLAG_LOADING);

    /** In chunks around the one that is edited. Blocks at its edge look at their neighbours. */
    private static final int TERRAIN_RADIUS = 1;

    /** As vanilla tells the blocks beside a changed one, whose own array is out of reach. */
    private static final Direction[] SHAPE_ORDER = {
            Direction.WEST, Direction.EAST, Direction.NORTH, Direction.SOUTH, Direction.DOWN, Direction.UP};

    private final CommandSourceStack source;
    private final ServerLevel level;
    private final BoundingBox region;

    /** From the source to the destination. */
    private final BlockPos offset;
    private final Predicate<BlockInWorld> filter;
    private final boolean strict;

    /** Null until it is copied. */
    private @Nullable CapturedSource captured;
    private boolean sourceRequested;

    /** What was at the destination before, by the order of placing. Empty for a strict clone, which tells nobody. */
    private final List<BlockState> statesBefore = new ArrayList<>();

    /** What puts the copied ticks behind the original ones of the same game tick. */
    private long tickOrderOffset;

    /** The packed chunk that this visit has found with all around it. */
    private long preparedChunk = ChunkPos.INVALID_CHUNK_POS;

    /** The packed chunk that was asked for last. */
    private long requestedChunk = ChunkPos.INVALID_CHUNK_POS;

    LiveClone(CommandSourceStack source, ServerLevel level, BoundingBox region, BlockPos offset,
              Predicate<BlockInWorld> filter, boolean strict) {
        this.source = source;
        this.level = level;
        this.region = region;
        this.offset = offset;
        this.filter = filter;
        this.strict = strict;
    }

    @Override
    public boolean begin() {
        this.preparedChunk = ChunkPos.INVALID_CHUNK_POS;
        return this.level.getServer().getLevel(this.level.dimension()) == this.level;
    }

    @Override
    public boolean capture() {
        int minChunkX = SectionPos.blockToSectionCoord(this.region.minX());
        int maxChunkX = SectionPos.blockToSectionCoord(this.region.maxX());
        int minChunkZ = SectionPos.blockToSectionCoord(this.region.minZ());
        int maxChunkZ = SectionPos.blockToSectionCoord(this.region.maxZ());
        if (!this.isLoaded(minChunkX, minChunkZ, maxChunkX, maxChunkZ)) {
            this.requestSource(minChunkX, minChunkZ, maxChunkX, maxChunkZ);
            return false;
        }

        CapturedSource capture = new CapturedSource(this.level, this.region, this.filter);
        try (ProblemReporter.ScopedCollector reporter = new ProblemReporter.ScopedCollector(LOGGER)) {
            for (int x = minChunkX; x <= maxChunkX; x++) {
                for (int z = minChunkZ; z <= maxChunkZ; z++) {
                    LevelChunk chunk = this.level.getChunkSource().getChunkNow(x, z);
                    if (chunk == null) {
                        this.requestSource(minChunkX, minChunkZ, maxChunkX, maxChunkZ);
                        return false;
                    }
                    capture.add(chunk, reporter);
                }
            }
        }
        this.orderTicks(capture.ticks());
        this.captured = capture;
        return true;
    }

    private void orderTicks(List<ScheduledTick<Block>> ticks) {
        long min = Long.MAX_VALUE;
        long max = Long.MIN_VALUE;
        for (ScheduledTick<Block> tick : ticks) {
            min = Math.min(min, tick.subTickOrder());
            max = Math.max(max, tick.subTickOrder());
        }
        this.tickOrderOffset = max - min + 1;
    }

    /** Also for the chunks that are there, as all are needed at once. */
    private void requestSource(int minChunkX, int minChunkZ, int maxChunkX, int maxChunkZ) {
        for (int x = minChunkX; x <= maxChunkX; x++) {
            for (int z = minChunkZ; z <= maxChunkZ; z++) {
                this.level.getChunkSource().addTicketWithRadius(TERRAIN, new ChunkPos(x, z), 0);
            }
        }
        if (!this.sourceRequested) {
            this.sourceRequested = true;
            // Loading begins when the server thread next looks for work, which it must do before it sleeps.
            LockSupport.unpark(Thread.currentThread());
        }
    }

    private boolean isLoaded(int minChunkX, int minChunkZ, int maxChunkX, int maxChunkZ) {
        for (int x = minChunkX; x <= maxChunkX; x++) {
            for (int z = minChunkZ; z <= maxChunkZ; z++) {
                if (ChunkPos.isValid(x, z) && this.level.getChunkSource().getChunkNow(x, z) == null) {
                    return false;
                }
            }
        }
        return true;
    }

    private CapturedSource captured() {
        if (this.captured == null) {
            throw new IllegalStateException("the source has not been copied yet");
        }
        return this.captured;
    }

    @Override
    public CloneOrder.@Nullable Kind kindOf(BlockPos pos) {
        return this.captured().kindOf(pos);
    }

    @Override
    public boolean prepare(BlockPos pos) {
        long chunk = ChunkPos.pack(pos.offset(this.offset));
        if (chunk == this.preparedChunk) {
            return true;
        }

        int chunkX = ChunkPos.getX(chunk);
        int chunkZ = ChunkPos.getZ(chunk);
        if (!this.isLoaded(chunkX - TERRAIN_RADIUS, chunkZ - TERRAIN_RADIUS,
                chunkX + TERRAIN_RADIUS, chunkZ + TERRAIN_RADIUS)) {
            this.level.getChunkSource().addTicketWithRadius(TERRAIN, ChunkPos.unpack(chunk), TERRAIN_RADIUS);
            if (chunk != this.requestedChunk) {
                this.requestedChunk = chunk;
                // As for the source.
                LockSupport.unpark(Thread.currentThread());
            }
            return false;
        }

        this.preparedChunk = chunk;
        this.requestedChunk = ChunkPos.INVALID_CHUNK_POS;
        return true;
    }

    @Override
    public boolean place(BlockPos pos) {
        BlockPos placed = pos.offset(this.offset);
        if (!this.strict) {
            this.statesBefore.add(this.level.getBlockState(placed));
        }

        // The barrier takes the old block entity away, also where the same block follows, and drops nothing.
        int flags = Block.UPDATE_CLIENTS | Block.UPDATE_SKIP_ALL_SIDEEFFECTS;
        this.level.setBlock(placed, Blocks.BARRIER.defaultBlockState(), flags);
        boolean changed = this.level.setBlock(placed, this.captured().stateAt(pos), flags);

        CapturedSource.Contents contents = this.captured().contentsAt(pos);
        if (contents != null) {
            this.fillEntity(placed, contents);
        }
        return changed;
    }

    private void fillEntity(BlockPos placed, CapturedSource.Contents contents) {
        BlockEntity entity = this.level.getBlockEntity(placed);
        if (entity == null) {
            return;
        }

        try (ProblemReporter.ScopedCollector reporter = new ProblemReporter.ScopedCollector(LOGGER)) {
            entity.loadCustomOnly(TagValueInput.create(reporter.forChild(entity.problemPath()),
                    this.level.registryAccess(), contents.tag()));
        }
        entity.setComponents(contents.components());
        entity.setChanged();
    }

    @Override
    public void settle(BlockPos pos, CloneOrder order) {
        BlockPos placed = pos.offset(this.offset);
        BlockState state = this.level.getBlockState(placed);
        Block block = this.captured().stateAt(pos).getBlock();
        if (!state.is(block)) {
            return;
        }

        state.onPlace(this.level, placed, Blocks.BARRIER.defaultBlockState(), false);
        if (this.level.getBlockState(placed) != state) {
            // Vanilla sets a block with a block entity to the source's state again, such as a hopper that is locked.
            if (order.kindOf(pos) != CloneOrder.Kind.BLOCK_ENTITY || !this.level.getBlockState(placed).is(block)) {
                return;
            }
            this.level.setBlock(placed, state, Block.UPDATE_CLIENTS);
        }

        // In vanilla there are barriers where blocks are still to come, so those never adapt to the earlier ones.
        for (Direction direction : SHAPE_ORDER) {
            if (!order.comesAfter(pos.relative(direction), pos)) {
                this.level.neighborShapeChanged(direction.getOpposite(), placed.relative(direction), placed, state,
                        Block.UPDATE_CLIENTS, Block.UPDATE_LIMIT - 1);
            }
        }
        state.updateIndirectNeighbourShapes(this.level, placed, Block.UPDATE_CLIENTS, Block.UPDATE_LIMIT - 1);
    }

    @Override
    public void updateNeighbours(int index, BlockPos pos) {
        this.level.updateNeighboursOnBlockSet(pos.offset(this.offset), this.statesBefore.get(index));
    }

    @Override
    public int tickCount() {
        return this.captured().ticks().size();
    }

    /** The time is the original's, so one that is due by now runs in the next tick. */
    @Override
    public void scheduleTick(int index) {
        ScheduledTick<Block> tick = this.captured().ticks().get(index);
        BlockPos placed = tick.pos().offset(this.offset);
        boolean loaded = this.level.getChunkSource().getChunkNow(SectionPos.blockToSectionCoord(placed.getX()),
                SectionPos.blockToSectionCoord(placed.getZ())) != null;
        if (loaded && this.level.getBlockState(placed).is(tick.type())) {
            this.level.getBlockTicks().schedule(new ScheduledTick<>(tick.type(), placed, tick.triggerTick(),
                    tick.priority(), tick.subTickOrder() + this.tickOrderOffset));
        }
    }

    @Override
    public void reportDone(int changed) {
        this.source.sendSuccess(() -> Component.translatable("commands.clone.success", changed), true);
    }

    @Override
    public void reportUnchanged() {
        this.source.sendFailure(Component.translatable("commands.clone.failed"));
    }

    @Override
    public void reportCancelled(int changed, String reason) {
        this.source.sendFailure(Component.literal(
                "/clone ended early: " + reason + ". It had changed " + changed + " block(s), which stay"));
    }
}
