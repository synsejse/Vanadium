package com.synsenetwork.vanadium.entity;

import com.synsenetwork.vanadium.compat.InheritedMethod;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.CrashReport;
import net.minecraft.CrashReportCategory;
import net.minecraft.ReportedException;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.InsideBlockEffectApplier;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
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
 * Which blocks an entity's movements touch, and what those do to it: exactly {@code Entity.checkInsideBlocks} with
 * {@code BlockGetter.forEachBlockIntersectedBetween} and its {@code addCollisionsAlongTravel}. A movement consists of
 * straight pieces, one per axis if the entity collided. Each visits the blocks at its start, those that the box enters
 * on its way and those at its end, each once.
 *
 * <p>It reads chunk sections directly, so that air costs neither a {@code BlockPos} nor {@code Level.getBlockState},
 * and looks the section up again after a block has done something.
 *
 * <p>Each thread keeps one, so that a movement allocates nothing or little: {@link #borrow} it, {@link #begin},
 * {@link #check} each movement, {@link #release}. Its fields are the thread's alone.
 */
final class InsideBlockSweep {
    /** {@code Entity.checkInsideBlocks} shrinks the box by this float, {@code addCollisionsAlongTravel} a block. */
    private static final double DEFLATION = 1.0E-5F;

    /** {@code BlockGetter.forEachBlockIntersectedBetween} takes a shorter movement for none. */
    private static final double STILL_SQR = Mth.square(1.0E-5F);

    /** {@code Entity.checkInsideBlocks} takes a longer movement for one that left the block. */
    private static final double FAR_SQR = Mth.square(0.9999900000002526);

    /** What {@code Entity.checkInsideBlocks} allows for one movement. */
    private static final int MAX_STEPS = 16;

    /** So many visited blocks have room for good; what more of them take is given back. */
    private static final int VISITED_CAPACITY = 96;

    private static final InheritedMethod DEFAULT_BOX =
            new InheritedMethod(Entity.class, "makeBoundingBox", Vec3.class);

    private static final ThreadLocal<InsideBlockSweep> LOCAL = ThreadLocal.withInitial(InsideBlockSweep::new);

    /** Keeps the fields below off the cache line of whatever lies before this, which may be another thread's. */
    @SuppressWarnings("unused")
    private long pad0, pad1, pad2, pad3, pad4, pad5, pad6, pad7;

    private boolean inUse;

    /** Whose movements these are, and where; null between two checks, so that a thread holds on to no level. */
    private @Nullable Entity entity;
    private @Nullable Level level;

    /** The entity's, as is the next: the packed blocks that have acted on it. Each does so once in a check. */
    private InsideBlockEffectApplier.@Nullable StepBasedCollector collector;
    private @Nullable LongSet touched;

    /** Whether its box follows from its dimensions alone. */
    private boolean defaultBox;

    /** The level's. The blocks of a debug level are in no section. */
    private boolean hasSections;
    private int bottomY;
    private int topY;
    private int bottomSectionY;

    /** The piece of a movement, and its ends as vectors as soon as something asks for them. */
    private double fromX;
    private double fromY;
    private double fromZ;
    private double toX;
    private double toY;
    private double toZ;
    private double dx;
    private double dy;
    private double dz;
    private @Nullable Vec3 from;
    private @Nullable Vec3 to;

    /** The box at its end. */
    private double minX;
    private double minY;
    private double minZ;
    private double maxX;
    private double maxY;
    private double maxZ;

    /** Whether it touches other blocks than at its start. Only then are the visited ones, packed, kept. */
    private boolean entersBlocks;
    private final LongOpenHashSet visited = new LongOpenHashSet(VISITED_CAPACITY);

    /** The steps it may take, and the one at which the last block was visited. */
    private int maxSteps;
    private int lastStep;

    /** The chunk and section of the last block. */
    private int chunkX;
    private int chunkZ;
    private @Nullable LevelChunk chunk;
    private int sectionIndex;
    private @Nullable LevelChunkSection section;

    private final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();

    /** This thread's; a new one within another check, when a block teleports the entity. */
    static InsideBlockSweep borrow() {
        InsideBlockSweep sweep = LOCAL.get();
        if (sweep.inUse) {
            return new InsideBlockSweep();
        }

        sweep.inUse = true;
        return sweep;
    }

    void release() {
        this.entity = null;
        this.level = null;
        this.chunk = null;
        this.section = null;
        this.inUse = false;
    }

    void begin(Entity entity, InsideBlockEffectApplier.StepBasedCollector collector, LongSet touched) {
        this.entity = entity;
        this.level = entity.level();
        this.collector = collector;
        this.touched = touched;
        this.defaultBox = DEFAULT_BOX.get(entity.getClass());
        this.hasSections = !this.level.isDebug();
        this.bottomY = this.level.getMinY();
        this.topY = this.level.getMaxY();
        this.bottomSectionY = this.level.getMinSectionY();
        this.chunkX = Integer.MIN_VALUE;
    }

    void check(Entity.Movement movement) {
        Vec3 from = movement.from();
        Vec3 to = movement.to();
        double dx = to.x - from.x;
        double dy = to.y - from.y;
        double dz = to.z - from.z;

        int stepsLeft = MAX_STEPS;
        if (movement.axisDependentOriginalMovement().isPresent() && dx * dx + dy * dy + dz * dz > 0) {
            List<Direction.Axis> axes = Direction.axisStepOrder(movement.axisDependentOriginalMovement().get());
            double x = from.x;
            double y = from.y;
            double z = from.z;
            for (int i = 0; i < axes.size(); i++) {
                Direction.Axis axis = axes.get(i);
                double nextX = axis == Direction.Axis.X ? x + dx : x;
                double nextY = axis == Direction.Axis.Y ? y + dy : y;
                double nextZ = axis == Direction.Axis.Z ? z + dz : z;
                if (nextX == x && nextY == y && nextZ == z) {
                    continue;
                }

                stepsLeft -= this.checkPiece(x, y, z, nextX, nextY, nextZ, stepsLeft);
                x = nextX;
                y = nextY;
                z = nextZ;
            }
        } else {
            stepsLeft -= this.checkPiece(from.x, from.y, from.z, to.x, to.y, to.z, stepsLeft);
        }
        if (stepsLeft <= 0) {
            this.checkPiece(to.x, to.y, to.z, to.x, to.y, to.z, 1);
        }
    }

    /** Returns how many steps it took. It ends early when they are used up or the entity dies. */
    private int checkPiece(double fromX, double fromY, double fromZ, double toX, double toY, double toZ,
                           int maxSteps) {
        if (!this.entity.isAlive() || maxSteps <= 0) {
            return 1;
        }

        this.fromX = fromX;
        this.fromY = fromY;
        this.fromZ = fromZ;
        this.toX = toX;
        this.toY = toY;
        this.toZ = toZ;
        this.dx = toX - fromX;
        this.dy = toY - fromY;
        this.dz = toZ - fromZ;
        this.from = null;
        this.to = null;
        this.maxSteps = maxSteps;
        this.lastStep = 0;

        // Entity.makeBoundingBox, without a vector for it and without a box that outlives setBox.
        if (this.defaultBox) {
            this.setBox(this.entity.dimensions.makeBoundingBox(toX, toY, toZ));
        } else {
            this.setBox(this.entity.makeBoundingBox(new Vec3(toX, toY, toZ)));
        }

        if (this.distanceSqr() < STILL_SQR) {
            this.visitStill();
        } else {
            this.visitMoving();
        }
        return this.lastStep + 1;
    }

    private void setBox(AABB box) {
        AABB deflated = box.deflate(DEFLATION);
        this.minX = deflated.minX;
        this.minY = deflated.minY;
        this.minZ = deflated.minZ;
        this.maxX = deflated.maxX;
        this.maxY = deflated.maxY;
        this.maxZ = deflated.maxZ;
    }

    private double distanceSqr() {
        return this.dx * this.dx + this.dy * this.dy + this.dz * this.dz;
    }

    /** The blocks of the box in the order of {@code BlockPos.betweenClosed}, for an entity that stands still. */
    private void visitStill() {
        this.entersBlocks = false;
        int startX = Mth.floor(this.minX);
        int startY = Mth.floor(this.minY);
        int startZ = Mth.floor(this.minZ);
        int width = Mth.floor(this.maxX) - startX;
        int height = Mth.floor(this.maxY) - startY;
        int depth = Mth.floor(this.maxZ) - startZ;
        for (int k = 0; k <= depth; k++) {
            for (int j = 0; j <= height; j++) {
                for (int i = 0; i <= width; i++) {
                    if (!this.visit(startX + i, startY + j, startZ + k, 0)) {
                        return;
                    }
                }
            }
        }
    }

    private void visitMoving() {
        this.entersBlocks = !keepsBlocks(this.minX, this.maxX, this.dx) || !keepsBlocks(this.minY, this.maxY, this.dy)
                || !keepsBlocks(this.minZ, this.maxZ, this.dz);
        if (this.entersBlocks) {
            this.visited.clear();
            this.visited.trim(VISITED_CAPACITY);
        }

        boolean goesOn = this.visitBox(
                Mth.floor(this.minX - this.dx), Mth.floor(this.minY - this.dy), Mth.floor(this.minZ - this.dz),
                Mth.floor(this.maxX - this.dx), Mth.floor(this.maxY - this.dy), Mth.floor(this.maxZ - this.dz), 0);
        if (!goesOn || !this.entersBlocks) {
            return;
        }

        int steps = this.followCorner();
        if (steps >= 0) {
            this.visitBox(Mth.floor(this.minX), Mth.floor(this.minY), Mth.floor(this.minZ),
                    Mth.floor(this.maxX), Mth.floor(this.maxY), Mth.floor(this.maxZ), steps + 1);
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

    /**
     * {@code BlockGetter.addCollisionsAlongTravel}: steps along the way of the box's furthest corner, and visits what
     * lies across the box at each block that it enters. Returns the number of steps, or -1 when the visit ended early.
     */
    private int followCorner() {
        double dx = this.dx;
        double dy = this.dy;
        double dz = this.dz;
        double sizeX = this.maxX - this.minX;
        double sizeY = this.maxY - this.minY;
        double sizeZ = this.maxZ - this.minZ;

        // BlockGetter.getFurthestCorner: which corner, as a direction from the centre.
        double distanceX = Math.abs(dx);
        double distanceY = Math.abs(dy);
        double distanceZ = Math.abs(dz);
        int signX = dx >= 0 ? 1 : -1;
        int signY = dy >= 0 ? 1 : -1;
        int signZ = dz >= 0 ? 1 : -1;
        int cornerX;
        int cornerY;
        int cornerZ;
        if (distanceX <= distanceY && distanceX <= distanceZ) {
            cornerX = -signX;
            cornerY = -signZ;
            cornerZ = signY;
        } else if (distanceY <= distanceZ) {
            cornerX = signZ;
            cornerY = -signY;
            cornerZ = -signX;
        } else {
            cornerX = -signY;
            cornerY = signX;
            cornerZ = -signZ;
        }

        double endX = Mth.lerp(0.5, this.minX, this.maxX) + sizeX * 0.5 * cornerX;
        double endY = Mth.lerp(0.5, this.minY, this.maxY) + sizeY * 0.5 * cornerY;
        double endZ = Mth.lerp(0.5, this.minZ, this.maxZ) + sizeZ * 0.5 * cornerZ;
        double startX = endX - dx;
        double startY = endY - dy;
        double startZ = endZ - dz;
        double rayX = endX - startX;
        double rayY = endY - startY;
        double rayZ = endZ - startZ;

        int stepX = Mth.sign(dx);
        int stepY = Mth.sign(dy);
        int stepZ = Mth.sign(dz);
        double tDeltaX = stepX == 0 ? Double.MAX_VALUE : stepX / dx;
        double tDeltaY = stepY == 0 ? Double.MAX_VALUE : stepY / dy;
        double tDeltaZ = stepZ == 0 ? Double.MAX_VALUE : stepZ / dz;
        double tMaxX = tDeltaX * (stepX > 0 ? 1 - Mth.frac(startX) : Mth.frac(startX));
        double tMaxY = tDeltaY * (stepY > 0 ? 1 - Mth.frac(startY) : Mth.frac(startY));
        double tMaxZ = tDeltaZ * (stepZ > 0 ? 1 - Mth.frac(startZ) : Mth.frac(startZ));

        int x = Mth.floor(startX);
        int y = Mth.floor(startY);
        int z = Mth.floor(startZ);
        int steps = 0;

        while (tMaxX <= 1 || tMaxY <= 1 || tMaxZ <= 1) {
            if (tMaxX < tMaxY) {
                if (tMaxX < tMaxZ) {
                    x += stepX;
                    tMaxX += tDeltaX;
                } else {
                    z += stepZ;
                    tMaxZ += tDeltaZ;
                }
            } else if (tMaxY < tMaxZ) {
                y += stepY;
                tMaxY += tDeltaY;
            } else {
                z += stepZ;
                tMaxZ += tDeltaZ;
            }

            double t = InsideBlockFastPath.clipUnitBox(x, y, z, startX, startY, startZ, rayX, rayY, rayZ);
            if (Double.isNaN(t)) {
                continue;
            }

            steps++;
            double hitX = clampInto(x, startX + t * rayX);
            double hitY = clampInto(y, startY + t * rayY);
            double hitZ = clampInto(z, startZ + t * rayZ);
            boolean goesOn = this.visitBox(x, y, z,
                    Mth.floor(hitX - sizeX * cornerX), Mth.floor(hitY - sizeY * cornerY),
                    Mth.floor(hitZ - sizeZ * cornerZ), steps);
            if (!goesOn) {
                return -1;
            }
        }
        return steps;
    }

    /** {@code value}, but inside the block at {@code block}. */
    private static double clampInto(int block, double value) {
        return Mth.clamp(value, block + DEFLATION, block + 1.0 - DEFLATION);
    }

    /**
     * Visits what hasn't been visited between two corners, in the order of
     * {@code BlockPos.betweenCornersInDirection}. Returns false when {@link #visit} ended it.
     */
    private boolean visitBox(int x0, int y0, int z0, int x1, int y1, int z1, int step) {
        int stepX = this.dx >= 0 ? 1 : -1;
        int stepY = this.dy >= 0 ? 1 : -1;
        int stepZ = this.dz >= 0 ? 1 : -1;
        int startX = this.dx >= 0 ? Math.min(x0, x1) : Math.max(x0, x1);
        int startY = this.dy >= 0 ? Math.min(y0, y1) : Math.max(y0, y1);
        int startZ = this.dz >= 0 ? Math.min(z0, z1) : Math.max(z0, z1);
        int width = Math.abs(x1 - x0);
        int height = Math.abs(y1 - y0);
        int depth = Math.abs(z1 - z0);

        boolean zBeforeX = Math.abs(this.dx) < Math.abs(this.dz);
        int outer = zBeforeX ? depth : width;
        int inner = zBeforeX ? width : depth;
        for (int i = 0; i <= height; i++) {
            int y = startY + stepY * i;
            for (int j = 0; j <= outer; j++) {
                for (int k = 0; k <= inner; k++) {
                    int x = startX + stepX * (zBeforeX ? k : j);
                    int z = startZ + stepZ * (zBeforeX ? j : k);
                    if (this.entersBlocks && !this.visited.add(BlockPos.asLong(x, y, z))) {
                        continue;
                    }
                    if (!this.visit(x, y, z, step)) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    /** Returns false when the piece ends here: no steps are left, or the entity died. */
    private boolean visit(int x, int y, int z, int step) {
        if (!this.entity.isAlive() || step >= this.maxSteps) {
            return false;
        }

        this.lastStep = step;
        BlockState state = this.stateAt(x, y, z);
        if (state != null && !state.isAir()) {
            this.touch(this.pos.set(x, y, z), state, step);
        }
        return true;
    }

    /** Null in a section of air and above and below the level. */
    private @Nullable BlockState stateAt(int x, int y, int z) {
        if (y < this.bottomY || y > this.topY) {
            return null;
        }

        if (x >> 4 != this.chunkX || z >> 4 != this.chunkZ) {
            this.chunkX = x >> 4;
            this.chunkZ = z >> 4;
            this.chunk = this.hasSections
                    ? this.level.getChunkSource().getChunkNow(this.chunkX, this.chunkZ) : null;
            this.sectionIndex = -1;
        }
        if (this.chunk == null) {
            return this.level.getBlockState(this.pos.set(x, y, z));
        }

        int index = (y >> 4) - this.bottomSectionY;
        if (index != this.sectionIndex) {
            this.sectionIndex = index;
            this.section = this.chunk.getSections()[index];
        }
        return this.section.hasOnlyAir() ? null : this.section.getBlockState(x & 15, y & 15, z & 15);
    }

    /** Lets a block that isn't air, and its fluid, act on the entity if the movement touches them. */
    private void touch(BlockPos pos, BlockState state, int step) {
        VoxelShape shape = state.getEntityInsideCollisionShape(this.level, pos, this.entity);
        FluidState fluid = state.getFluidState();
        boolean inBlock = shape == Shapes.block();
        boolean inFluid = false;
        if (!inBlock && !shape.isEmpty() || !fluid.isEmpty()) {
            if (this.from == null) {
                this.from = new Vec3(this.fromX, this.fromY, this.fromZ);
                this.to = new Vec3(this.toX, this.toY, this.toZ);
            }
            inBlock = inBlock || this.entity.collidedWithShapeMovingFrom(this.from, this.to,
                    shape.move(new Vec3(pos)).toAabbs());
            inFluid = !fluid.isEmpty() && this.entity.collidedWithFluid(fluid, pos, this.from, this.to);
        }
        if (!inBlock && !inFluid || !this.touched.add(pos.asLong())) {
            return;
        }

        // What follows may change blocks and chunks.
        this.chunkX = Integer.MIN_VALUE;
        if (inBlock) {
            try {
                boolean precise = this.distanceSqr() > FAR_SQR
                        || this.minX < pos.getX() + 1 && this.maxX > pos.getX()
                        && this.minY < pos.getY() + 1 && this.maxY > pos.getY()
                        && this.minZ < pos.getZ() + 1 && this.maxZ > pos.getZ();
                this.collector.advanceStep(step);
                state.entityInside(this.level, pos, this.entity, this.collector, precise);
                this.entity.onInsideBlock(state);
            } catch (Throwable e) {
                CrashReport report = CrashReport.forThrowable(e, "Colliding entity with block");
                CrashReportCategory block = report.addCategory("Block being collided with");
                CrashReportCategory.populateBlockDetails(block, this.level, pos, state);
                this.entity.fillCrashReportCategory(report.addCategory("Entity being checked for collision"));
                throw new ReportedException(report);
            }
        }
        if (inFluid) {
            this.collector.advanceStep(step);
            fluid.entityInside(this.level, pos, this.entity, this.collector);
        }
    }
}
