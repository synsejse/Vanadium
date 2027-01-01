package com.synsenetwork.vanadium.fill;

import it.unimi.dsi.fastutil.longs.LongArrayList;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.blocks.BlockInput;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.pattern.BlockInWorld;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Predicate;

/** The edits of one {@code /fill} in a live level, each as {@code FillCommand.fillBlocks} does it. Server thread. */
final class LiveFill implements FillHost {
    /** Keeps the chunks for fifteen seconds, as a wide box comes back to them in each row. Nothing in them ticks. */
    private static final TicketType TERRAIN = new TicketType(300, TicketType.FLAG_LOADING);

    /** In chunks around the one that is edited. Blocks at its edge look at their neighbours. */
    private static final int TERRAIN_RADIUS = 1;

    private final CommandSourceStack source;
    private final ServerLevel level;
    private final BoundingBox region;
    private final BlockInput block;
    private final FillModeAccess mode;
    private final @Nullable Predicate<BlockInWorld> predicate;
    private final boolean strict;

    /** Packed positions of the blocks that have to tell their neighbours, and what was there before, by index. */
    private final LongArrayList placed = new LongArrayList();
    private final List<BlockState> statesBefore = new ArrayList<>();

    /** The packed chunk that this visit has found with all around it. */
    private long preparedChunk = ChunkPos.INVALID_CHUNK_POS;

    /** The packed chunk that was asked for last. */
    private long requestedChunk = ChunkPos.INVALID_CHUNK_POS;

    LiveFill(CommandSourceStack source, BoundingBox region, BlockInput block, FillModeAccess mode,
             @Nullable Predicate<BlockInWorld> predicate, boolean strict) {
        this.source = source;
        this.level = source.getLevel();
        this.region = region;
        this.block = block;
        this.mode = mode;
        this.predicate = predicate;
        this.strict = strict;
    }

    @Override
    public boolean begin() {
        this.preparedChunk = ChunkPos.INVALID_CHUNK_POS;
        return this.level.getServer().getLevel(this.level.dimension()) == this.level;
    }

    @Override
    public boolean prepare(BlockPos pos) {
        long chunk = ChunkPos.pack(pos);
        if (chunk == this.preparedChunk) {
            return true;
        }

        if (!this.isSurrounded(ChunkPos.getX(chunk), ChunkPos.getZ(chunk))) {
            this.level.getChunkSource().addTicketWithRadius(TERRAIN, ChunkPos.unpack(chunk), TERRAIN_RADIUS);
            if (chunk != this.requestedChunk) {
                this.requestedChunk = chunk;
                // Loading begins when the server thread next looks for work, which it must do before it sleeps.
                LockSupport.unpark(Thread.currentThread());
            }
            return false;
        }

        this.preparedChunk = chunk;
        this.requestedChunk = ChunkPos.INVALID_CHUNK_POS;
        return true;
    }

    private boolean isSurrounded(int chunkX, int chunkZ) {
        for (int x = chunkX - TERRAIN_RADIUS; x <= chunkX + TERRAIN_RADIUS; x++) {
            for (int z = chunkZ - TERRAIN_RADIUS; z <= chunkZ + TERRAIN_RADIUS; z++) {
                if (ChunkPos.isValid(x, z) && this.level.getChunkSource().getChunkNow(x, z) == null) {
                    return false;
                }
            }
        }
        return true;
    }

    @Override
    public boolean place(BlockPos pos) {
        if (this.predicate != null && !this.predicate.test(new BlockInWorld(this.level, pos, true))) {
            return false;
        }

        BlockState before = this.level.getBlockState(pos);
        boolean destroyed = this.mode.vanadium$affector().affect(this.level, pos);
        BlockInput input = this.mode.vanadium$filter().filter(this.region, pos, this.block, this.level);
        int flags = Block.UPDATE_CLIENTS | (this.strict ? Block.UPDATE_SKIP_ALL_SIDEEFFECTS
                : Block.UPDATE_SKIP_BLOCK_ENTITY_SIDEEFFECTS);
        if (input == null || !input.place(this.level, pos, flags)) {
            return destroyed;
        }

        if (!this.strict) {
            this.placed.add(pos.asLong());
            this.statesBefore.add(before);
        }
        return true;
    }

    @Override
    public int placedCount() {
        return this.placed.size();
    }

    @Override
    public BlockPos placedAt(int index) {
        return BlockPos.of(this.placed.getLong(index));
    }

    @Override
    public void updateNeighbours(int index) {
        this.level.updateNeighboursOnBlockSet(this.placedAt(index), this.statesBefore.get(index));
    }

    @Override
    public void reportDone(int changed) {
        this.source.sendSuccess(() -> Component.translatable("commands.fill.success", changed), true);
    }

    @Override
    public void reportUnchanged() {
        this.source.sendFailure(Component.translatable("commands.fill.failed"));
    }

    @Override
    public void reportCancelled(int changed, String reason) {
        this.source.sendFailure(Component.literal(
                "/fill ended early: " + reason + ". It had changed " + changed + " block(s), which stay"));
    }
}
