package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.column.ColumnDirectory;
import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.publication.Publications;
import com.synsenetwork.vanadium.terrain.TerrainBlock;
import com.synsenetwork.vanadium.terrain.TerrainSection;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.piston.MovingPistonBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.AABB;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Live checks of {@link ColumnDirectory} against the chunks of a real server. They use a directory of their own, which
 * no hook reports to, and put the blocks back that they change.
 */
final class ColumnChecks {
    private static final long LIMIT_NANOS = TimeUnit.SECONDS.toNanos(30);

    /** Where no chunk of the fixture is loaded. */
    private static final int FAR_CHUNK = 10_000;

    private final ServerLevel level;
    private final Publications publications = new Publications(1, 4, 64);
    private final ColumnDirectory directory;

    /** In the air, in the corner of chunk 0 0, with neighbours in chunk -1 0. */
    private final BlockPos corner;

    private ColumnChecks(ServerLevel level) {
        this.level = level;
        this.directory = new ColumnDirectory(level, 0, this.publications, this.publications.publisher(0));
        this.corner = new BlockPos(0, level.getMinY() + 2 * SectionPos.SECTION_SIZE, 0);
    }

    /** Server thread, outside of the tick of the level's chunks. Loads chunks 0 0 and -1 0. */
    static void run(ServerLevel level) {
        ColumnChecks checks = new ColumnChecks(level);
        try (ColumnDirectory _ = checks.directory) {
            checks.copiesOnlyWhatIsAskedFor();
            checks.followsChangedBlocks();
            checks.followsBlockEntities();
            checks.startsAnewAfterAnUnload();
            checks.loadsNothing();
            checks.refusesOtherThreads();
        }
    }

    private void copiesOnlyWhatIsAskedFor() {
        this.level.getChunk(0, 0);
        this.level.getChunk(-1, 0);
        int floor = this.level.getMinSectionY();
        check(this.read(0, floor, 0) == null, "a section was there before anybody asked for it");
        this.capture(0, floor, 0);
        check(this.read(0, floor + 1, 0) == null, "a section was copied that nobody asked for");
        this.checkMatchesWorld(0, floor, 0);

        TerrainSection below = this.read(0, floor - 1, 0);
        check(below != null && below.isCollisionFree(), "below the world is no air");
        TerrainSection above = this.read(FAR_CHUNK, this.level.getMaxSectionY() + 1, 0);
        check(above != null && above.isCollisionFree(), "above the world is no air");
    }

    private void followsChangedBlocks() {
        int sectionY = SectionPos.blockToSectionCoord(this.corner.getY());
        this.directory.prepare(new AABB(this.corner).inflate(1.0));
        this.capture(0, sectionY, 0);
        this.capture(-1, sectionY, 0);
        Plan reader = this.publications.newPlan();
        this.directory.view(reader).section(0, sectionY, 0);
        Plan neighbour = this.publications.newPlan();
        this.directory.view(neighbour).section(-1, sectionY, 0);
        this.directory.update(this.corner);
        check(reader.isCurrent(), "an update without a change was published");

        BlockState before = this.level.getBlockState(this.corner);
        this.place(Blocks.STONE.defaultBlockState());
        check(!reader.isCurrent(), "a plan outlived a change of what it read");
        check(neighbour.isCurrent(), "a change failed a plan that read only the chunk beside it");
        this.checkMatchesWorld(0, sectionY, 0);

        // Its shape depends on the position.
        this.place(Blocks.BAMBOO.defaultBlockState());
        this.checkMatchesWorld(0, sectionY, 0);
        this.place(before);
        this.checkMatchesWorld(0, sectionY, 0);
    }

    /** A moving piston has no shape before its block entity is there, which vanilla installs after the block. */
    private void followsBlockEntities() {
        int sectionY = SectionPos.blockToSectionCoord(this.corner.getY());
        BlockState before = this.level.getBlockState(this.corner);
        BlockState moving = Blocks.MOVING_PISTON.defaultBlockState();
        this.place(moving);
        check(this.block(this.corner).shape().isEmpty(), "a moving piston without a block entity has a shape");

        this.level.setBlockEntity(MovingPistonBlock.newMovingBlockEntity(this.corner, moving,
                Blocks.STONE.defaultBlockState(), Direction.EAST, true, false));
        this.directory.update(this.corner);
        check(!this.block(this.corner).shape().isEmpty(), "the shape of a moving piston was not copied again");
        this.checkMatchesWorld(0, sectionY, 0);
        this.place(before);
        this.checkMatchesWorld(0, sectionY, 0);
    }

    private void startsAnewAfterAnUnload() {
        int floor = this.level.getMinSectionY();
        LevelChunk chunk = this.level.getChunk(0, 0);
        this.capture(-1, floor, 0);
        Plan reader = this.publications.newPlan();
        this.directory.view(reader).section(0, floor, 0);
        Plan neighbour = this.publications.newPlan();
        this.directory.view(neighbour).section(-1, floor, 0);

        this.directory.unload(chunk);
        this.directory.unload(chunk);
        check(!reader.isCurrent(), "a plan outlived the chunk that it read");
        check(neighbour.isCurrent(), "an unloaded chunk failed a plan that read only the one beside it");
        check(this.read(0, floor, 0) == null, "terrain is left of a chunk that was unloaded");

        // The level still has the chunk: only this directory was told otherwise.
        this.capture(0, floor, 0);
        check(!reader.isCurrent(), "a plan took a chunk for the one before it");
        this.checkMatchesWorld(0, floor, 0);
    }

    private void loadsNothing() {
        int floor = this.level.getMinSectionY();
        check(this.read(FAR_CHUNK, floor, 0) == null, "terrain of a chunk that isn't loaded");
        this.directory.pump();
        check(this.read(FAR_CHUNK, floor, 0) == null, "terrain of a chunk that isn't loaded");
        check(this.level.getChunkSource().getChunkNow(FAR_CHUNK, 0) == null, "a reader loaded a chunk");
    }

    private void refusesOtherThreads() {
        boolean[] refused = new boolean[1];
        Thread other = Thread.ofPlatform().daemon().start(() -> {
            try {
                this.directory.pump();
            } catch (IllegalStateException _) {
                refused[0] = true;
            }
        });
        try {
            check(other.join(Duration.ofSeconds(30)), "another thread did not return");
        } catch (InterruptedException e) {
            throw new AssertionError("interrupted", e);
        }
        check(refused[0], "another thread could pump");
    }

    /** Without effects on the blocks around it or on what was there. */
    private void place(BlockState state) {
        this.level.setBlock(this.corner, state, Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SKIP_ALL_SIDEEFFECTS);
        this.directory.update(this.corner);
    }

    private @Nullable TerrainSection read(int sectionX, int sectionY, int sectionZ) {
        return this.directory.view(this.publications.newPlan()).section(sectionX, sectionY, sectionZ);
    }

    private TerrainBlock block(BlockPos pos) {
        TerrainSection section = this.read(SectionPos.blockToSectionCoord(pos.getX()),
                SectionPos.blockToSectionCoord(pos.getY()), SectionPos.blockToSectionCoord(pos.getZ()));
        if (section == null) {
            throw new AssertionError("nothing is captured at " + pos);
        }
        return section.block(pos.getX(), pos.getY(), pos.getZ());
    }

    /** Asks for a section of a loaded chunk until it is there. */
    private void capture(int sectionX, int sectionY, int sectionZ) {
        long deadline = System.nanoTime() + LIMIT_NANOS;
        while (this.read(sectionX, sectionY, sectionZ) == null) {
            check(System.nanoTime() - deadline < 0, "a section of a loaded chunk was not captured");
            this.directory.pump();
        }
    }

    private void checkMatchesWorld(int sectionX, int sectionY, int sectionZ) {
        LevelChunk chunk = this.level.getChunk(sectionX, sectionZ);
        for (BlockPos pos : BlockPos.betweenClosed(
                SectionPos.of(sectionX, sectionY, sectionZ).origin(),
                SectionPos.of(sectionX, sectionY, sectionZ).origin().offset(15, 15, 15))) {
            TerrainBlock expected = TerrainBlock.capture(this.level, chunk, pos, chunk.getBlockState(pos));
            check(this.block(pos).equals(expected), "the copy of " + pos + " differs from the world");
        }
    }
}
