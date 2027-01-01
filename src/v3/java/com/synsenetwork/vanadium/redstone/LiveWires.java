package com.synsenetwork.vanadium.redstone;

import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RedstoneWireBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;

/** The dust of a live level. Except for {@link #handBack} it never waits for a chunk. */
record LiveWires(ServerLevel level) implements WireHost {
    /** In blocks: vanilla tells the neighbours of a wire's neighbours when its power changes. */
    private static final int REACH = 2;

    /**
     * Loads chunks and lets nothing in them tick, and isn't saved. Its time begins once the chunk in the middle is
     * there, and begins anew with each {@link #request}. As long as a portal's, so that a clock at the edge of the
     * terrain doesn't load the same chunks again and again.
     */
    private static final TicketType TERRAIN = new TicketType(300, TicketType.FLAG_LOADING);

    @Override
    public BlockGetter blocks() {
        return this.level;
    }

    @Override
    public int blockSignal(BlockPos pos) {
        return ((RedstoneWireBlock) Blocks.REDSTONE_WIRE).getBlockSignal(this.level, pos);
    }

    @Override
    public boolean isLoaded(int chunkX, int chunkZ) {
        return this.level.getChunkSource().getChunkNow(chunkX, chunkZ) != null;
    }

    @Override
    public void request(long chunk) {
        this.level.getChunkSource().addTicketWithRadius(TERRAIN, ChunkPos.unpack(chunk), 1);
    }

    @Override
    public void markUnsaved(long chunk) {
        LevelChunk loaded = this.level.getChunkSource().getChunkNow(ChunkPos.getX(chunk), ChunkPos.getZ(chunk));
        if (loaded != null) {
            loaded.markUnsaved();
        }
    }

    /** Wires of the circuit hear nothing, because they have the power that the others' changes give them. */
    @Override
    public void install(WireCircuit circuit, int[] powers) {
        LongLinkedOpenHashSet listeners = new LongLinkedOpenHashSet();
        for (int wire = 0; wire < circuit.size(); wire++) {
            if (powers[wire] != circuit.powerBefore(wire)) {
                BlockPos pos = BlockPos.of(circuit.positions()[wire]);
                this.setPower(pos, circuit.states()[wire], powers[wire]);
                for (BlockPos listener : BlockPos.withinManhattan(pos, REACH)) {
                    listeners.add(listener.asLong());
                }
            }
        }
        if (listeners.isEmpty()) {
            return;
        }

        LongOpenHashSet wires = new LongOpenHashSet(circuit.positions());
        for (LongIterator positions = listeners.iterator(); positions.hasNext(); ) {
            long position = positions.nextLong();
            BlockPos pos = BlockPos.of(position);
            BlockState state = this.level.getBlockState(pos);
            if (!state.isAir() && !(WireTerrain.isWire(state) && wires.contains(position))) {
                this.level.neighborChanged(state, pos, Blocks.REDSTONE_WIRE, null, false);
            }
        }
    }

    /** Tells clients, and observers by their shape update. */
    private void setPower(BlockPos pos, BlockState before, int power) {
        if (this.level.getBlockState(pos) == before) {
            this.level.setBlock(pos, before.setValue(RedstoneWireBlock.POWER, power),
                    Block.UPDATE_CLIENTS | Block.UPDATE_SKIP_SHAPE_UPDATE_ON_WIRE);
        } else {
            // A block that saw another wire change has changed this one.
            this.level.neighborChanged(pos, Blocks.REDSTONE_WIRE, null);
        }
    }

    @Override
    public void handBack(BlockPos pos) {
        this.level.neighborChanged(pos, Blocks.REDSTONE_WIRE, null);
    }
}
