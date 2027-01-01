package com.synsenetwork.vanadium.redstone;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RedstoneWireBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Blocks without a level, in which each change tells the wires up to two steps away, as vanilla's does. Where a live
 * level would wait for a chunk, it fails.
 */
final class WireWorld implements WireHost, BlockGetter {
    private static final int REACH = 2;
    private static final int CHUNK_SIZE = 16;

    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private final Map<BlockPos, BlockState> states = new HashMap<>();

    /** Signals from blocks that aren't dust, by the wire that gets them. */
    private final Map<BlockPos, Integer> signals = new HashMap<>();

    /** Chunks that are missing. Only the test and {@link #handBack} bring them back. */
    final Set<ChunkPos> unloaded = new HashSet<>();

    /** Chunks that were requested with those around them, in this order. */
    final List<ChunkPos> requested = new ArrayList<>();
    final List<BlockPos> handedBack = new ArrayList<>();
    final Set<ChunkPos> unsaved = new HashSet<>();

    /** Stands for the mixin: vanilla updates the wire itself if this is false. */
    private Predicate<BlockPos> defer = _ -> true;

    void connect(RedstoneTurns turns) {
        this.defer = turns::defer;
    }

    static BlockState wire(int power) {
        return Blocks.REDSTONE_WIRE.defaultBlockState().setValue(RedstoneWireBlock.POWER, power);
    }

    /** Places a wire without power on a block. */
    void placeWire(BlockPos pos, BlockState ground) {
        this.place(pos.below(), ground);
        this.place(pos, wire(0));
    }

    void placeWire(BlockPos pos) {
        this.placeWire(pos, Blocks.STONE.defaultBlockState());
    }

    void place(BlockPos pos, BlockState state) {
        this.states.put(pos.immutable(), state);
        this.update(pos);
    }

    void setSignal(BlockPos wire, int signal) {
        this.signals.put(wire.immutable(), signal);
        this.update(wire);
    }

    /** A change by somebody else. Vanilla loads the chunks of its neighbours for that, whoever lets them go again. */
    private void update(BlockPos center) {
        for (BlockPos pos : BlockPos.withinManhattan(center, REACH)) {
            if (WireTerrain.isWire(this.stateAt(pos))) {
                this.updateWire(pos.immutable());
            }
        }
    }

    private void updateWire(BlockPos pos) {
        if (this.defer.test(pos)) {
            return;
        }

        int power = this.givenPower(pos);
        if (this.power(pos) != power) {
            this.place(pos, wire(power));
        }
    }

    int power(BlockPos pos) {
        return this.stateAt(pos).getValue(RedstoneWireBlock.POWER);
    }

    /** What {@code RedstoneWireEvaluator} calculates from the wires around this one. */
    private int givenPower(BlockPos pos) {
        int strongest = 0;
        for (Direction direction : Direction.Plane.HORIZONTAL) {
            BlockPos beside = pos.relative(direction);
            strongest = Math.max(strongest, this.wirePower(beside));
            boolean conducts = this.getBlockState(beside).isRedstoneConductor(this, beside);
            if (conducts && !this.getBlockState(pos.above()).isRedstoneConductor(this, pos.above())) {
                strongest = Math.max(strongest, this.wirePower(beside.above()));
            } else if (!conducts) {
                strongest = Math.max(strongest, this.wirePower(beside.below()));
            }
        }
        return Math.max(this.blockSignal(pos), strongest - 1);
    }

    private int wirePower(BlockPos pos) {
        return WireTerrain.isWire(this.getBlockState(pos)) ? this.power(pos) : 0;
    }

    /** Every wire must have the power that vanilla's rule gives it, which only one state of the world fulfils. */
    void checkSettled() {
        for (Map.Entry<BlockPos, BlockState> entry : this.states.entrySet()) {
            if (WireTerrain.isWire(entry.getValue())) {
                assertEquals(this.givenPower(entry.getKey()), this.power(entry.getKey()),
                        () -> "the power at " + entry.getKey());
            }
        }
    }

    @Override
    public BlockGetter blocks() {
        return this;
    }

    @Override
    public int blockSignal(BlockPos pos) {
        // It can come through a conductor beside the wire.
        for (Direction direction : Direction.Plane.HORIZONTAL) {
            this.getBlockState(pos.relative(direction, REACH));
        }
        return this.signals.getOrDefault(pos, 0);
    }

    @Override
    public boolean isLoaded(int chunkX, int chunkZ) {
        return !this.unloaded.contains(new ChunkPos(chunkX, chunkZ));
    }

    @Override
    public void request(long chunk) {
        this.requested.add(ChunkPos.unpack(chunk));
    }

    @Override
    public void markUnsaved(long chunk) {
        ChunkPos pos = ChunkPos.unpack(chunk);
        if (!this.unloaded.contains(pos)) {
            this.unsaved.add(pos);
        }
    }

    @Override
    public void install(WireCircuit circuit, int[] powers) {
        Set<BlockPos> inside = new HashSet<>();
        for (long position : circuit.positions()) {
            inside.add(BlockPos.of(position));
        }
        Set<BlockPos> changed = new HashSet<>();
        for (int i = 0; i < circuit.size(); i++) {
            if (powers[i] != circuit.powerBefore(i)) {
                BlockPos pos = BlockPos.of(circuit.positions()[i]);
                this.states.put(pos, wire(powers[i]));
                changed.add(pos);
            }
        }
        for (BlockPos center : changed) {
            this.checkSurrounded(center);
            for (BlockPos pos : BlockPos.withinManhattan(center, REACH)) {
                if (!inside.contains(pos) && WireTerrain.isWire(this.getBlockState(pos))) {
                    this.updateWire(pos.immutable());
                }
            }
        }
    }

    /** A block that hears of the change can look further, as a piston does. */
    private void checkSurrounded(BlockPos pos) {
        for (int x = -CHUNK_SIZE; x <= CHUNK_SIZE; x += CHUNK_SIZE) {
            for (int z = -CHUNK_SIZE; z <= CHUNK_SIZE; z += CHUNK_SIZE) {
                this.getBlockState(pos.offset(x, 0, z));
            }
        }
    }

    @Override
    public void handBack(BlockPos pos) {
        this.handedBack.add(pos);
        this.unloaded.clear();
        this.updateWire(pos);
    }

    @Override
    public BlockState getBlockState(BlockPos pos) {
        assertFalse(this.unloaded.contains(ChunkPos.containing(pos)),
                () -> "the server thread would wait for the chunk of " + pos);
        return this.stateAt(pos);
    }

    /** Also in a chunk that is missing. */
    private BlockState stateAt(BlockPos pos) {
        return this.states.getOrDefault(pos, Blocks.AIR.defaultBlockState());
    }

    @Override
    public FluidState getFluidState(BlockPos pos) {
        return this.getBlockState(pos).getFluidState();
    }

    @Override
    public @Nullable BlockEntity getBlockEntity(BlockPos pos) {
        return null;
    }

    @Override
    public int getHeight() {
        return 384;
    }

    @Override
    public int getMinY() {
        return -64;
    }
}
