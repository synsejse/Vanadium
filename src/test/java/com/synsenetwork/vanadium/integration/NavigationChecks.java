package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.navigation.BlockChanges;
import com.synsenetwork.vanadium.navigation.BlockChangesAccess;
import com.synsenetwork.vanadium.navigation.NavigationAccess;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.ai.navigation.PathNavigation;
import net.minecraft.world.entity.animal.pig.Pig;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.pathfinder.Path;

import java.lang.reflect.Field;

import static com.synsenetwork.vanadium.live.Checks.check;

/** A mob on its way finds a new path when a block changes near the old one, looking for changes in its own tick. */
final class NavigationChecks {
    private static final Field LAST_RECOMPUTE = Reflection.field(PathNavigation.class, "timeLastRecompute");

    /** How many blocks a pig has to walk, to the east. */
    private static final int LENGTH = 10;

    /** Where the pig that ticks sets out, and the block that falls on its way. */
    private static final ChunkPos CHUNK = new ChunkPos(210, 210);
    private static final int FLOOR = 80;
    private static final BlockPos START = CHUNK.getBlockAt(2, FLOOR, 8);
    private static final BlockPos FALLEN = START.east(LENGTH - 2);

    private static final Runnable NO_CHANGE = () -> {
    };

    private final ServerLevel level;
    private final BlockChanges changes;
    private Pig pig;

    /** The pig's before the block fell. */
    private Path path;

    NavigationChecks(ServerLevel level) {
        this.level = level;
        this.changes = ((BlockChangesAccess) level).vanadium$blockChanges();
    }

    void run() {
        BlockPos start = new BlockPos(3, this.level.getHeight(Heightmap.Types.MOTION_BLOCKING, 8, 8), 8);
        BlockPos onPath = start.east(LENGTH / 2);
        BlockState before = this.level.getBlockState(onPath);
        BlockState stone = Blocks.STONE.defaultBlockState();
        BlockState torch = Blocks.TORCH.defaultBlockState();
        try {
            check(!this.recomputes(start, 0, NO_CHANGE), "a path was recomputed without a change");
            check(this.recomputes(start, 0, () -> this.place(onPath, stone)),
                    "a new block on the path went unnoticed");
            check(this.recomputes(start, 0, () -> this.place(onPath, before)), "a removed block went unnoticed");
            check(!this.recomputes(start, 0, () -> this.place(onPath, torch)),
                    "a block without collision made a mob recompute");
            this.level.setBlock(onPath, before, Block.UPDATE_ALL);
            check(!this.recomputes(start, 0, () -> this.noteFarChange(start)), "a far change made a mob recompute");
            check(!this.recomputes(start, 30, NO_CHANGE),
                    "a mob that had to wait looked for a new path without a reason");
            check(this.recomputes(start, 30, () -> this.place(onPath, stone)),
                    "a mob that had to wait missed a change");
            this.level.setBlock(onPath, before, Block.UPDATE_ALL);
            check(this.recomputes(start, 100, NO_CHANGE), "a mob that missed more than is known kept its path");
        } finally {
            this.level.setBlock(onPath, before, Block.UPDATE_ALL);
        }
        System.out.println("NAVIGATION_CHECKS_PASSED");
    }

    /**
     * Whether a pig that walks from here when the change happens finds a new path at its next look, for which it is
     * late by so many publications: changes far away.
     */
    private boolean recomputes(BlockPos start, int missed, Runnable change) {
        Pig pig = this.walkingPig(start);
        this.changes.publish();
        look(pig);
        Path path = pig.getNavigation().getPath();
        check(path != null, "the pig lost its path before anything changed");

        change.run();
        look(pig);
        check(pig.getNavigation().getPath() == path, "a change was seen before it was published");
        this.changes.publish();
        for (int i = 0; i < missed; i++) {
            this.noteFarChange(start);
            this.changes.publish();
        }
        look(pig);

        Path again = pig.getNavigation().getPath();
        if (again == path) {
            return false;
        }

        BlockPos onPath = start.east(LENGTH / 2);
        check(again == null || this.level.getBlockState(onPath).isAir() || !leadsThrough(again, onPath),
                "the new path leads through the new block");
        return true;
    }

    private void noteFarChange(BlockPos start) {
        this.changes.note(start.offset(0, 0, 200));
    }

    private void place(BlockPos pos, BlockState state) {
        BlockState old = this.level.getBlockState(pos);
        this.level.setBlock(pos, state, Block.UPDATE_ALL);
        // This chunk does not tick yet, so setBlock left this out.
        this.level.sendBlockUpdated(pos, old, state, Block.UPDATE_ALL);
    }

    private static void look(Pig pig) {
        PathNavigation navigation = pig.getNavigation();
        // Vanilla puts off a recomputation within 20 ticks of the last one, and this world is younger than that.
        Reflection.set(LAST_RECOMPUTE, navigation, pig.level().getGameTime() - 21);
        ((NavigationAccess) navigation).vanadium$lookForBlockChanges();
    }

    /** The same in real ticks, which publish the changes and have each mob look. */
    void schedule(TickedChecks checks) {
        checks.then("force a chunk for a walking pig", () ->
                this.level.setChunkForced(CHUNK.x(), CHUNK.z(), true));
        checks.awaitAsync("the pig's chunk to tick entities", 100, () -> this.level.isPositionEntityTicking(START));

        checks.then("a pig sets out", () -> {
            this.clearChunk();
            this.pig = this.walkingPig(START);
            // It does nothing but walk.
            this.pig.removeAllGoals(_ -> true);
            check(this.level.addFreshEntity(this.pig), "the pig was not added");
        });

        checks.then("a block falls on its way", () -> {
            this.path = this.pig.getNavigation().getPath();
            check(this.path != null, "the pig stopped at " + this.pig.position());
            this.level.setBlockAndUpdate(FALLEN, Blocks.STONE.defaultBlockState());
        });

        checks.await("the pig to find a way around it", 5, () -> this.pig.getNavigation().getPath() != this.path);

        checks.then("the way around", () -> {
            Path way = this.pig.getNavigation().getPath();
            check(way != null, "the pig gave up");
            check(!leadsThrough(way, FALLEN), "the new way leads through the block");
            this.pig.discard();
            this.level.setBlockAndUpdate(FALLEN, Blocks.AIR.defaultBlockState());
            this.level.setChunkForced(CHUNK.x(), CHUNK.z(), false);
            System.out.println("NAVIGATION_TICK_CHECKS_PASSED");
        });
    }

    /** Leaves nothing in the pig's way but a floor. */
    private void clearChunk() {
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                BlockPos column = CHUNK.getBlockAt(x, FLOOR, z);
                this.level.setBlock(column.below(), Blocks.STONE.defaultBlockState(), Block.UPDATE_CLIENTS);
                for (int y = 0; y < 4; y++) {
                    this.level.setBlock(column.above(y), Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
                }
            }
        }
    }

    /** Not in the level, so nothing but this check ticks it. */
    private Pig walkingPig(BlockPos start) {
        Pig pig = new Pig(EntityTypes.PIG, this.level);
        pig.setPos(start.getX() + 0.5, start.getY(), start.getZ() + 0.5);
        pig.setOnGround(true);
        check(pig.getNavigation().moveTo(start.getX() + LENGTH + 0.5, start.getY(), start.getZ() + 0.5, 1),
                "the pig found no path");
        return pig;
    }

    private static boolean leadsThrough(Path path, BlockPos pos) {
        for (int i = 0; i < path.getNodeCount(); i++) {
            if (path.getNodePos(i).equals(pos)) {
                return true;
            }
        }
        return false;
    }
}
