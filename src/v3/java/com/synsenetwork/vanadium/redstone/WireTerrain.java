package com.synsenetwork.vanadium.redstone;

import it.unimi.dsi.fastutil.longs.LongArrayList;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RedstoneWireBlock;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Which wires take power from each other, by the rules of vanilla's {@code RedstoneWireEvaluator}. That isn't always
 * mutual: dust on glass takes power from the dust below it, and gives none back. Server thread.
 *
 * <p>Ask {@link #hasInputs} before any other question about a wire.
 */
final class WireTerrain {
    /** In blocks: a signal comes through a conductor beside the wire. */
    private static final int INPUT_REACH = 2;

    private final WireHost host;

    /** Only used within {@link #isSettled}. */
    private final LongArrayList feeders = new LongArrayList();

    WireTerrain(WireHost host) {
        this.host = host;
    }

    static boolean isWire(BlockState state) {
        return state.is(Blocks.REDSTONE_WIRE);
    }

    /** The packed position of the chunk that a wire is in. */
    static long chunkOf(long wire) {
        return ChunkPos.pack(SectionPos.blockToSectionCoord(BlockPos.getX(wire)),
                SectionPos.blockToSectionCoord(BlockPos.getZ(wire)));
    }

    /** Whether all is there that the power of a wire at this position depends on, and the position itself. */
    boolean hasInputs(BlockPos pos) {
        int west = SectionPos.blockToSectionCoord(pos.getX() - INPUT_REACH);
        int east = SectionPos.blockToSectionCoord(pos.getX() + INPUT_REACH);
        int north = SectionPos.blockToSectionCoord(pos.getZ() - INPUT_REACH);
        int south = SectionPos.blockToSectionCoord(pos.getZ() + INPUT_REACH);
        return this.host.isLoaded(west, north)
                && (east == west || this.host.isLoaded(east, north))
                && (south == north || this.host.isLoaded(west, south))
                && (east == west || south == north || this.host.isLoaded(east, south));
    }

    /**
     * Whether a packed chunk and the eight around it are there. Then blocks beside its wires can react to them without
     * waiting for a chunk, also a piston, which looks twelve blocks ahead. Vanilla ticks no chunk without these.
     */
    boolean isSurrounded(long chunk) {
        int chunkX = ChunkPos.getX(chunk);
        int chunkZ = ChunkPos.getZ(chunk);
        for (int x = chunkX - 1; x <= chunkX + 1; x++) {
            for (int z = chunkZ - 1; z <= chunkZ + 1; z++) {
                if (!this.host.isLoaded(x, z)) {
                    return false;
                }
            }
        }
        return true;
    }

    BlockState state(BlockPos pos) {
        return this.host.blocks().getBlockState(pos);
    }

    private boolean isWire(BlockPos pos) {
        return isWire(this.state(pos));
    }

    private boolean isConductor(BlockPos pos) {
        return this.state(pos).isRedstoneConductor(this.host.blocks(), pos);
    }

    /** Adds the packed positions of the wires that a wire at this position takes power from. */
    void addFeeders(BlockPos pos, LongArrayList found) {
        boolean covered = this.isConductor(pos.above());
        for (Direction direction : Direction.Plane.HORIZONTAL) {
            BlockPos beside = pos.relative(direction);
            this.addWire(beside, found);
            if (!this.isConductor(beside)) {
                this.addWire(beside.below(), found);
            } else if (!covered) {
                this.addWire(beside.above(), found);
            }
        }
    }

    /** Adds the packed positions of the wires that take power from one at this position. */
    void addReaders(BlockPos pos, LongArrayList found) {
        boolean covered = this.isConductor(pos.above());
        boolean supported = this.isConductor(pos.below());
        for (Direction direction : Direction.Plane.HORIZONTAL) {
            BlockPos beside = pos.relative(direction);
            this.addWire(beside, found);
            if (!covered) {
                this.addWire(beside.above(), found);
            }
            if (supported && !this.isConductor(beside)) {
                this.addWire(beside.below(), found);
            }
        }
    }

    private void addWire(BlockPos pos, LongArrayList found) {
        if (this.isWire(pos)) {
            found.add(pos.asLong());
        }
    }

    /** The power of the wire at a packed position. */
    int power(long wire) {
        return this.state(BlockPos.of(wire)).getValue(RedstoneWireBlock.POWER);
    }

    /**
     * Whether a wire has the power that its surroundings give it. Power fades with each step, so wires can't keep each
     * other powered: once every wire is settled, all have the one power that is right.
     */
    boolean isSettled(BlockPos pos, int power) {
        int given = this.host.blockSignal(pos);
        this.feeders.clear();
        this.addFeeders(pos, this.feeders);
        for (int i = 0; i < this.feeders.size(); i++) {
            given = Math.max(given, this.power(this.feeders.getLong(i)) - 1);
        }
        return given == power;
    }
}
