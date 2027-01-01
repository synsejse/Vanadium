package com.synsenetwork.vanadium.entity;

import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.CrashReport;
import net.minecraft.CrashReportCategory;
import net.minecraft.ReportedException;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityDimensions;
import net.minecraft.world.entity.InsideBlockEffectApplier;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkSource;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jspecify.annotations.Nullable;

import java.util.List;

/**
 * Exact implementation of {@code Entity.checkInsideBlocks} that allocates nothing or little.
 *
 * <p>Preserves vanilla's axis step order, its budget of {@link #MAX_STEPS}, {@code StepBasedCollector.advanceStep}
 * calls, {@code visitedBlocks} deduplication across sub-steps, fluid/shape collision checks, crash-report wrapping, and
 * {@code Entity.makeBoundingBox(Vec3)} subclass overrides.
 *
 * <p>Most mob ticks either stay within the same integer block bounds ({@link #scanStill}, {@link #scanMoving}: no
 * allocation and no heap write) or cross one block face ({@link InsideBlockSweep}, of which each thread keeps one).
 * Each reads chunk sections directly, so that air costs neither a {@code BlockPos} nor {@code Level.getBlockState},
 * and looks the section up again after a block has done something. That is written out three times, because the first
 * two keep the chunk and section of the last block in locals.
 */
public final class InsideBlockFastPath {
    /** {@code Entity.checkInsideBlocks} and {@code BlockGetter.addCollisionsAlongTravel} shrink boxes by this float. */
    static final double DEFLATION = 1.0E-5F;

    /** {@code BlockGetter.forEachBlockIntersectedBetween} takes a shorter movement for none. */
    private static final double STILL_SQR = Mth.square(1.0E-5F);

    /** {@code Entity.checkInsideBlocks} takes a longer movement for one that left the block. */
    static final double FAR_SQR = Mth.square(0.9999900000002526);

    /** What {@code Entity.checkInsideBlocks} allows for one movement. */
    private static final int MAX_STEPS = 16;

    /** {@code AABB.clip}'s tolerance. */
    private static final double CLIP_EPSILON = 1.0E-7;

    private InsideBlockFastPath() {
    }

    /** @param defaultBox whether the entity's class leaves {@code makeBoundingBox(Vec3)} as {@code Entity} has it */
    public static void checkInsideBlocks(Entity entity, Level level, List<Entity.Movement> movements,
                                         InsideBlockEffectApplier.StepBasedCollector collector, LongSet visitedBlocks,
                                         boolean defaultBox) {
        int count = movements.size();
        for (int i = 0; i < count; i++) {
            Entity.Movement movement = movements.get(i);
            Vec3 from = movement.from();
            Vec3 to = movement.to();
            double dx = to.x - from.x;
            double dy = to.y - from.y;
            double dz = to.z - from.z;

            int maxSteps = MAX_STEPS;
            if (movement.axisDependentOriginalMovement().isPresent() && dx * dx + dy * dy + dz * dz > 0) {
                List<Direction.Axis> axes =
                        Direction.axisStepOrder(movement.axisDependentOriginalMovement().get());
                Vec3 start = from;
                double x = from.x;
                double y = from.y;
                double z = from.z;
                for (int j = 0; j < axes.size(); j++) {
                    Direction.Axis axis = axes.get(j);
                    double nextX = axis == Direction.Axis.X ? x + dx : x;
                    double nextY = axis == Direction.Axis.Y ? y + dy : y;
                    double nextZ = axis == Direction.Axis.Z ? z + dz : z;
                    if (nextX == x && nextY == y && nextZ == z) {
                        continue;
                    }

                    Vec3 end = nextX == to.x && nextY == to.y && nextZ == to.z ? to : null;
                    maxSteps -= checkSegment(entity, level, defaultBox, x, y, z, nextX, nextY, nextZ, start, end,
                            collector, visitedBlocks, maxSteps);
                    start = end;
                    x = nextX;
                    y = nextY;
                    z = nextZ;
                }
            } else {
                maxSteps -= checkSegment(entity, level, defaultBox, from.x, from.y, from.z, to.x, to.y, to.z, from, to,
                        collector, visitedBlocks, maxSteps);
            }
            if (maxSteps <= 0) {
                checkSegment(entity, level, defaultBox, to.x, to.y, to.z, to.x, to.y, to.z, to, to,
                        collector, visitedBlocks, 1);
            }
        }
        if (!visitedBlocks.isEmpty()) {
            visitedBlocks.clear();
        }
    }

    /**
     * One straight piece of a movement. Returns how many steps it took.
     *
     * @param from the start as a vector, if there is one already; {@code to} likewise
     */
    private static int checkSegment(Entity entity, Level level, boolean defaultBox,
                                    double fromX, double fromY, double fromZ, double toX, double toY, double toZ,
                                    @Nullable Vec3 from, @Nullable Vec3 to,
                                    InsideBlockEffectApplier.StepBasedCollector collector, LongSet visitedBlocks,
                                    int maxSteps) {
        if (!entity.isAlive() || maxSteps <= 0) {
            return 1;
        }

        double minX;
        double minY;
        double minZ;
        double maxX;
        double maxY;
        double maxZ;
        if (defaultBox) {
            EntityDimensions dimensions = entity.dimensions;
            double halfWidth = dimensions.width() / 2.0F;
            double x0 = toX - halfWidth + DEFLATION;
            double x1 = toX + halfWidth - DEFLATION;
            double y0 = toY + DEFLATION;
            double y1 = toY + dimensions.height() - DEFLATION;
            double z0 = toZ - halfWidth + DEFLATION;
            double z1 = toZ + halfWidth - DEFLATION;

            // As AABB's constructor: a box thinner than what is taken off it is turned round.
            minX = x0 <= x1 ? x0 : x1;
            maxX = x0 <= x1 ? x1 : x0;
            minY = y0 <= y1 ? y0 : y1;
            maxY = y0 <= y1 ? y1 : y0;
            minZ = z0 <= z1 ? z0 : z1;
            maxZ = z0 <= z1 ? z1 : z0;
        } else {
            to = to == null ? new Vec3(toX, toY, toZ) : to;
            AABB box = entity.makeBoundingBox(to).deflate(DEFLATION);
            minX = box.minX;
            minY = box.minY;
            minZ = box.minZ;
            maxX = box.maxX;
            maxY = box.maxY;
            maxZ = box.maxZ;
        }

        double dx = toX - fromX;
        double dy = toY - fromY;
        double dz = toZ - fromZ;
        if (dx * dx + dy * dy + dz * dz < STILL_SQR) {
            scanStill(entity, level, fromX, fromY, fromZ, toX, toY, toZ, from, to,
                    minX, minY, minZ, maxX, maxY, maxZ, collector, visitedBlocks);
            return 1;
        }
        if (keepsBlocks(minX, maxX, dx) && keepsBlocks(minY, maxY, dy) && keepsBlocks(minZ, maxZ, dz)) {
            scanMoving(entity, level, fromX, fromY, fromZ, toX, toY, toZ, from, to,
                    minX, minY, minZ, maxX, maxY, maxZ, collector, visitedBlocks);
            return 1;
        }

        InsideBlockSweep sweep = InsideBlockSweep.borrow();
        try {
            sweep.begin(entity, level, collector, visitedBlocks);
            sweep.setMovement(fromX, fromY, fromZ, toX, toY, toZ, from, to);
            sweep.setBox(minX, minY, minZ, maxX, maxY, maxZ);
            return sweep.run(maxSteps);
        } finally {
            sweep.release();
        }
    }

    /**
     * Whether a movement by {@code distance}, after which a box reaches from {@code min} to {@code max} on this axis,
     * touches the same blocks on it all the way. It doesn't when it goes down to exactly a block's edge, where
     * {@code addCollisionsAlongTravel} also takes the block beyond.
     */
    private static boolean keepsBlocks(double min, double max, double distance) {
        int first = Mth.floor(min);
        int last = Mth.floor(max);
        return Mth.floor(min - distance) == first && Mth.floor(max - distance) == last
                && (distance >= 0 || min > first && max > last);
    }

    /** The blocks of the box in the order of {@code BlockPos.betweenClosed}, for an entity that stands still. */
    private static void scanStill(Entity entity, Level level,
                                  double fromX, double fromY, double fromZ, double toX, double toY, double toZ,
                                  @Nullable Vec3 from, @Nullable Vec3 to,
                                  double minX, double minY, double minZ, double maxX, double maxY, double maxZ,
                                  InsideBlockEffectApplier.StepBasedCollector collector, LongSet visitedBlocks) {
        ChunkSource chunks = level.getChunkSource();
        // The blocks of a debug level are in no section.
        boolean hasSections = !level.isDebug();
        int minSectionY = level.getMinSectionY();
        int firstY = Math.max(Mth.floor(minY), level.getMinY());
        int lastY = Math.min(Mth.floor(maxY), level.getMaxY());
        // Where a broken speed has brought an entity to the largest int, a loop up to that would never end.
        int lastX = Math.min(Mth.floor(maxX), Integer.MAX_VALUE - 1);
        int lastZ = Math.min(Mth.floor(maxZ), Integer.MAX_VALUE - 1);

        int chunkX = Integer.MIN_VALUE;
        int chunkZ = Integer.MIN_VALUE;
        LevelChunk chunk = null;
        int sectionIndex = -1;
        LevelChunkSection section = null;
        BlockPos.MutableBlockPos pos = null;
        for (int z = Mth.floor(minZ); z <= lastZ; z++) {
            for (int y = firstY; y <= lastY; y++) {
                for (int x = Mth.floor(minX); x <= lastX; x++) {
                    if (!entity.isAlive()) {
                        return;
                    }

                    if (x >> 4 != chunkX || z >> 4 != chunkZ) {
                        chunkX = x >> 4;
                        chunkZ = z >> 4;
                        chunk = hasSections ? chunks.getChunkNow(chunkX, chunkZ) : null;
                        sectionIndex = -1;
                    }
                    BlockState state;
                    if (chunk == null) {
                        pos = pos == null ? new BlockPos.MutableBlockPos() : pos;
                        state = level.getBlockState(pos.set(x, y, z));
                    } else {
                        if ((y >> 4) - minSectionY != sectionIndex) {
                            sectionIndex = (y >> 4) - minSectionY;
                            section = chunk.getSections()[sectionIndex];
                        }
                        if (section.hasOnlyAir()) {
                            continue;
                        }

                        state = section.getBlockState(x & 15, y & 15, z & 15);
                    }
                    if (state.isAir()) {
                        continue;
                    }

                    pos = pos == null ? new BlockPos.MutableBlockPos() : pos;
                    pos.set(x, y, z);
                    VoxelShape shape = state.getEntityInsideCollisionShape(level, pos, entity);
                    FluidState fluid = state.getFluidState();
                    if (needsVectors(shape, fluid)) {
                        from = from == null ? new Vec3(fromX, fromY, fromZ) : from;
                        to = to == null ? new Vec3(toX, toY, toZ) : to;
                    }
                    if (touch(entity, level, pos, state, shape, fluid, from, to, false,
                            minX, minY, minZ, maxX, maxY, maxZ, 0, collector, visitedBlocks)) {
                        chunkX = Integer.MIN_VALUE;
                    }
                }
            }
        }
    }

    /**
     * The blocks of the box in the order of {@code BlockPos.betweenCornersInDirection}, for an entity that touches no
     * others on its way.
     */
    private static void scanMoving(Entity entity, Level level,
                                   double fromX, double fromY, double fromZ, double toX, double toY, double toZ,
                                   @Nullable Vec3 from, @Nullable Vec3 to,
                                   double minX, double minY, double minZ, double maxX, double maxY, double maxZ,
                                   InsideBlockEffectApplier.StepBasedCollector collector, LongSet visitedBlocks) {
        ChunkSource chunks = level.getChunkSource();
        boolean hasSections = !level.isDebug();
        int minSectionY = level.getMinSectionY();
        int firstY = Math.max(Mth.floor(minY), level.getMinY());
        int lastY = Math.min(Mth.floor(maxY), level.getMaxY());

        double dx = toX - fromX;
        double dy = toY - fromY;
        double dz = toZ - fromZ;
        boolean far = dx * dx + dy * dy + dz * dz > FAR_SQR;
        int stepX = dx >= 0 ? 1 : -1;
        int stepY = dy >= 0 ? 1 : -1;
        int stepZ = dz >= 0 ? 1 : -1;
        int startX = Mth.floor(dx >= 0 ? minX : maxX);
        int startZ = Mth.floor(dz >= 0 ? minZ : maxZ);
        int width = Mth.floor(maxX) - Mth.floor(minX);
        int depth = Mth.floor(maxZ) - Mth.floor(minZ);
        boolean zBeforeX = Math.abs(dx) < Math.abs(dz);
        int outer = zBeforeX ? depth : width;
        int inner = zBeforeX ? width : depth;

        int chunkX = Integer.MIN_VALUE;
        int chunkZ = Integer.MIN_VALUE;
        LevelChunk chunk = null;
        int sectionIndex = -1;
        LevelChunkSection section = null;
        BlockPos.MutableBlockPos pos = null;
        for (int y = dy >= 0 ? firstY : lastY; y >= firstY && y <= lastY; y += stepY) {
            for (int i = 0; i <= outer; i++) {
                for (int j = 0; j <= inner; j++) {
                    if (!entity.isAlive()) {
                        return;
                    }

                    int x = startX + stepX * (zBeforeX ? j : i);
                    int z = startZ + stepZ * (zBeforeX ? i : j);
                    if (x >> 4 != chunkX || z >> 4 != chunkZ) {
                        chunkX = x >> 4;
                        chunkZ = z >> 4;
                        chunk = hasSections ? chunks.getChunkNow(chunkX, chunkZ) : null;
                        sectionIndex = -1;
                    }
                    BlockState state;
                    if (chunk == null) {
                        pos = pos == null ? new BlockPos.MutableBlockPos() : pos;
                        state = level.getBlockState(pos.set(x, y, z));
                    } else {
                        if ((y >> 4) - minSectionY != sectionIndex) {
                            sectionIndex = (y >> 4) - minSectionY;
                            section = chunk.getSections()[sectionIndex];
                        }
                        if (section.hasOnlyAir()) {
                            continue;
                        }

                        state = section.getBlockState(x & 15, y & 15, z & 15);
                    }
                    if (state.isAir()) {
                        continue;
                    }

                    pos = pos == null ? new BlockPos.MutableBlockPos() : pos;
                    pos.set(x, y, z);
                    VoxelShape shape = state.getEntityInsideCollisionShape(level, pos, entity);
                    FluidState fluid = state.getFluidState();
                    if (needsVectors(shape, fluid)) {
                        from = from == null ? new Vec3(fromX, fromY, fromZ) : from;
                        to = to == null ? new Vec3(toX, toY, toZ) : to;
                    }
                    if (touch(entity, level, pos, state, shape, fluid, from, to, far,
                            minX, minY, minZ, maxX, maxY, maxZ, 0, collector, visitedBlocks)) {
                        chunkX = Integer.MIN_VALUE;
                    }
                }
            }
        }
    }

    /** Whether {@link #touch} needs the ends of the movement as vectors. */
    static boolean needsVectors(VoxelShape shape, FluidState fluid) {
        return shape != Shapes.block() && !shape.isEmpty() || !fluid.isEmpty();
    }

    /**
     * Lets a block that isn't air, and its fluid, act on the entity if the movement touches them, once per movement.
     * Returns whether it did: that may have changed blocks and chunks.
     *
     * @param from null only if nothing {@link #needsVectors}; {@code to} likewise
     */
    static boolean touch(Entity entity, Level level, BlockPos pos, BlockState state, VoxelShape shape,
                         FluidState fluid, @Nullable Vec3 from, @Nullable Vec3 to, boolean far,
                         double minX, double minY, double minZ, double maxX, double maxY, double maxZ, int step,
                         InsideBlockEffectApplier.StepBasedCollector collector, LongSet visitedBlocks) {
        boolean inBlock = shape == Shapes.block() || !shape.isEmpty()
                && entity.collidedWithShapeMovingFrom(from, to, shape.move(new Vec3(pos)).toAabbs());
        boolean inFluid = !fluid.isEmpty() && entity.collidedWithFluid(fluid, pos, from, to);
        if (!inBlock && !inFluid || !visitedBlocks.add(pos.asLong())) {
            return false;
        }

        if (inBlock) {
            try {
                boolean precise = far
                        || minX < pos.getX() + 1 && maxX > pos.getX()
                        && minY < pos.getY() + 1 && maxY > pos.getY()
                        && minZ < pos.getZ() + 1 && maxZ > pos.getZ();
                collector.advanceStep(step);
                state.entityInside(level, pos, entity, collector, precise);
                entity.onInsideBlock(state);
            } catch (Throwable e) {
                CrashReport report = CrashReport.forThrowable(e, "Colliding entity with block");
                CrashReportCategory block = report.addCategory("Block being collided with");
                CrashReportCategory.populateBlockDetails(block, level, pos, state);
                entity.fillCrashReportCategory(report.addCategory("Entity being checked for collision"));
                throw new ReportedException(report);
            }
        }
        if (inFluid) {
            collector.advanceStep(step);
            fluid.entityInside(level, pos, entity, collector);
        }
        return true;
    }

    /**
     * {@code AABB.clip} of a whole block, in primitives. Returns which part of the ray lies before it, between 0 and
     * 1, or NaN if the ray doesn't hit it.
     */
    static double clipUnitBox(int x, int y, int z, double fromX, double fromY, double fromZ,
                              double dx, double dy, double dz) {
        double nearest = 1;
        if (Math.abs(dx) > CLIP_EPSILON) {
            nearest = clipFace(nearest, dx > 0 ? x : x + 1, fromX, dx, y, fromY, dy, z, fromZ, dz);
        }
        if (Math.abs(dy) > CLIP_EPSILON) {
            nearest = clipFace(nearest, dy > 0 ? y : y + 1, fromY, dy, z, fromZ, dz, x, fromX, dx);
        }
        if (Math.abs(dz) > CLIP_EPSILON) {
            nearest = clipFace(nearest, dz > 0 ? z : z + 1, fromZ, dz, x, fromX, dx, y, fromY, dy);
        }
        return nearest < 1 ? nearest : Double.NaN;
    }

    /**
     * {@code AABB.clipPoint}: which part of the ray lies before the block's face at {@code face} on axis a, if it hits
     * that and is less than {@code nearest}; otherwise {@code nearest}. The block's lower corner on the other axes is
     * at {@code b} and {@code c}.
     */
    private static double clipFace(double nearest, int face, double fromA, double da, int b, double fromB, double db,
                                   int c, double fromC, double dc) {
        double t = (face - fromA) / da;
        if (!(t > 0 && t < nearest)) {
            return nearest;
        }

        double hitB = fromB + t * db;
        double hitC = fromC + t * dc;
        boolean hits = b - CLIP_EPSILON < hitB && hitB < b + 1 + CLIP_EPSILON
                && c - CLIP_EPSILON < hitC && hitC < c + 1 + CLIP_EPSILON;
        return hits ? t : nearest;
    }
}
