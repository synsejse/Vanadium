package com.synsenetwork.vanadium.hubbench;

import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Container;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.List;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * A rectangle of the flat world beside the {@link Hub} that a part of {@link Survival} is built on. Positions count
 * from its north-west corner, and from the first layer above the ground. Server thread.
 */
final class Site {
    private final ServerLevel level;
    private final BlockPos corner;

    /** The middle of each chunk that it touches. */
    private final List<BlockPos> chunks = new ArrayList<>();

    /**
     * @param corner the north-west one, above the ground
     * @param width  along x, in blocks
     * @param depth  along z, in blocks
     */
    Site(ServerLevel level, BlockPos corner, int width, int depth) {
        this.level = level;
        this.corner = corner;
        int lastX = SectionPos.blockToSectionCoord(corner.getX() + width - 1);
        int lastZ = SectionPos.blockToSectionCoord(corner.getZ() + depth - 1);
        for (int x = SectionPos.blockToSectionCoord(corner.getX()); x <= lastX; x++) {
            for (int z = SectionPos.blockToSectionCoord(corner.getZ()); z <= lastZ; z++) {
                this.chunks.add(new ChunkPos(x, z).getMiddleBlockPosition(corner.getY()));
            }
        }
    }

    /** Asks for the chunks and keeps them ticking. Doesn't wait for them. */
    void load() {
        for (BlockPos chunk : this.chunks) {
            this.level.getChunkSource().updateChunkForced(ChunkPos.containing(chunk), true);
        }
    }

    boolean isLoaded() {
        return this.chunks.stream().allMatch(this.level::isPositionEntityTicking);
    }

    BlockPos at(int x, int y, int z) {
        return this.corner.offset(x, y, z);
    }

    BlockState state(int x, int y, int z) {
        return this.level.getBlockState(this.at(x, y, z));
    }

    void place(int x, int y, int z, BlockState state) {
        this.level.setBlockAndUpdate(this.at(x, y, z), state);
    }

    /** {@link #place} for a fence, which then joins those that are there. */
    void placeConnected(int x, int y, int z, BlockState state) {
        this.place(x, y, z, Block.updateFromNeighbourShapes(state, this.level, this.at(x, y, z)));
    }

    /** A closed room from the corner on, whose floor replaces the ground. The sizes are the inner ones. */
    void placeRoom(int width, int height, int depth, BlockState wall) {
        for (int x = 0; x <= width + 1; x++) {
            for (int z = 0; z <= depth + 1; z++) {
                boolean isWall = x == 0 || z == 0 || x == width + 1 || z == depth + 1;
                for (int y = -1; y <= height; y++) {
                    if (isWall || y == -1 || y == height) {
                        this.place(x, y, z, wall);
                    }
                }
            }
        }
    }

    Container container(int x, int y, int z) {
        if (this.level.getBlockEntity(this.at(x, y, z)) instanceof Container container) {
            return container;
        }
        throw new AssertionError("no container at " + this.at(x, y, z));
    }

    /** As many full stacks as there are slots. */
    void fillContainer(int x, int y, int z, Item item) {
        Container container = this.container(x, y, z);
        for (int slot = 0; slot < container.getContainerSize(); slot++) {
            container.setItem(slot, new ItemStack(item, item.getDefaultMaxStackSize()));
        }
    }

    /** A mob in the middle of this block that is not in the level yet, and stays there however far everyone is. */
    <T extends Mob> T createMob(EntityType<T> type, int x, int z) {
        T mob = type.create(this.level, EntitySpawnReason.COMMAND);
        check(mob != null, () -> "could not create " + type);
        mob.snapTo(this.at(x, 0, z), 0, 0);
        mob.setPersistenceRequired();
        return mob;
    }
}
