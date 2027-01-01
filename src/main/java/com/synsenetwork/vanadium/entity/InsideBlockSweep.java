package com.synsenetwork.vanadium.entity;

import com.synsenetwork.vanadium.tick.TickThread;
import it.unimi.dsi.fastutil.HashCommon;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.InsideBlockEffectApplier;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jspecify.annotations.Nullable;

import java.util.Arrays;

/**
 * The part of {@link InsideBlockFastPath} for a movement into other blocks: exactly
 * {@code BlockGetter.forEachBlockIntersectedBetween} and its {@code addCollisionsAlongTravel}, which visit the blocks
 * at the start, those that the box enters on its way and those at the end, each once.
 *
 * <p>Each thread keeps one, so that a movement allocates nothing: {@link #borrow} it, {@link #begin}, set the movement
 * and the box, {@link #run}, {@link #release}. Its fields are the thread's alone.
 */
final class InsideBlockSweep {
    private static final int VISITED_CAPACITY = 256;
    private static final int VISITED_MASK = VISITED_CAPACITY - 1;

    /** With more positions than this they move to {@link #overflow}. */
    private static final int VISITED_MAX_LOAD = 160;

    private static final ThreadLocal<InsideBlockSweep> LOCAL = ThreadLocal.withInitial(InsideBlockSweep::new);

    /** Keeps the counters below off the cache line of whatever lies before this, which may be another thread's. */
    @SuppressWarnings("unused")
    private long pad0, pad1, pad2, pad3, pad4, pad5, pad6, pad7;

    private boolean inUse;

    /**
     * A hash table of the positions visited in this movement, by open addressing. A slot is taken if it has the
     * current generation, so that the next movement only has to count up.
     */
    final int[] visitedGenerations = new int[VISITED_CAPACITY];
    private final long[] visitedPositions = new long[VISITED_CAPACITY];
    int generation = 1;
    private int visitedCount;
    private @Nullable LongOpenHashSet overflow;

    /** What is being checked; null between movements, so that a thread holds on to no level. */
    private @Nullable Entity entity;
    private @Nullable Level level;
    private InsideBlockEffectApplier.@Nullable StepBasedCollector collector;
    private @Nullable LongSet visitedBlocks;
    private int maxSteps;

    /** The level's. The blocks of a debug level are in no section. */
    private boolean hasSections;
    private int bottomY;
    private int topY;
    private int bottomSectionY;

    /** The movement, and its ends as vectors as soon as something asks for them. */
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

    /** The box at the end of the movement. */
    private double minX;
    private double minY;
    private double minZ;
    private double maxX;
    private double maxY;
    private double maxZ;

    /** The chunk and section of the last block. */
    private int chunkX;
    private int chunkZ;
    private @Nullable LevelChunk chunk;
    private int sectionIndex;
    private @Nullable LevelChunkSection section;

    private final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();

    /** The step at which the last block was visited. */
    private int lastStep;

    /** This thread's; a new one within another movement, when a block teleports the entity. */
    static InsideBlockSweep borrow() {
        InsideBlockSweep sweep;
        if (Thread.currentThread() instanceof TickThread worker) {
            if (worker.insideBlockScratch == null) {
                worker.insideBlockScratch = new InsideBlockSweep();
            }
            sweep = (InsideBlockSweep) worker.insideBlockScratch;
        } else {
            sweep = LOCAL.get();
        }

        if (sweep.inUse) {
            return new InsideBlockSweep();
        }

        sweep.inUse = true;
        sweep.forgetVisited();
        return sweep;
    }

    void release() {
        this.entity = null;
        this.level = null;
        this.collector = null;
        this.visitedBlocks = null;
        this.from = null;
        this.to = null;
        this.chunk = null;
        this.section = null;
        this.inUse = false;
    }

    /** For tests. */
    boolean isInUse() {
        return this.inUse;
    }

    void begin(Entity entity, Level level, InsideBlockEffectApplier.StepBasedCollector collector,
               LongSet visitedBlocks) {
        this.entity = entity;
        this.level = level;
        this.collector = collector;
        this.visitedBlocks = visitedBlocks;
        this.hasSections = !level.isDebug();
        this.bottomY = level.getMinY();
        this.topY = level.getMaxY();
        this.bottomSectionY = level.getMinSectionY();
        this.chunkX = Integer.MIN_VALUE;
        this.lastStep = 0;
    }

    /** @param from the start as a vector, if there is one already; {@code to} likewise */
    void setMovement(double fromX, double fromY, double fromZ, double toX, double toY, double toZ,
                     @Nullable Vec3 from, @Nullable Vec3 to) {
        this.fromX = fromX;
        this.fromY = fromY;
        this.fromZ = fromZ;
        this.toX = toX;
        this.toY = toY;
        this.toZ = toZ;
        this.dx = toX - fromX;
        this.dy = toY - fromY;
        this.dz = toZ - fromZ;
        this.from = from;
        this.to = to;
    }

    /** The box at the end of the movement, shrunk by {@link InsideBlockFastPath#DEFLATION}. */
    void setBox(double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
        this.minX = minX;
        this.minY = minY;
        this.minZ = minZ;
        this.maxX = maxX;
        this.maxY = maxY;
        this.maxZ = maxZ;
    }

    /** Returns how many steps the movement took. It ends early when they are used up or the entity dies. */
    int run(int maxSteps) {
        this.maxSteps = maxSteps;
        boolean goesOn = this.visitBox(
                Mth.floor(this.minX - this.dx), Mth.floor(this.minY - this.dy), Mth.floor(this.minZ - this.dz),
                Mth.floor(this.maxX - this.dx), Mth.floor(this.maxY - this.dy), Mth.floor(this.maxZ - this.dz), 0);
        if (goesOn) {
            int steps = this.followCorner();
            if (steps >= 0) {
                this.visitBox(Mth.floor(this.minX), Mth.floor(this.minY), Mth.floor(this.minZ),
                        Mth.floor(this.maxX), Mth.floor(this.maxY), Mth.floor(this.maxZ), steps + 1);
            }
        }
        return this.lastStep + 1;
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
        return Mth.clamp(value, block + InsideBlockFastPath.DEFLATION, block + 1.0 - InsideBlockFastPath.DEFLATION);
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
                    if (this.addVisited(BlockPos.asLong(x, y, z)) && !this.visit(x, y, z, step)) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    /** Returns false when the movement ends here: no steps are left, or the entity died. */
    private boolean visit(int x, int y, int z, int step) {
        if (!this.entity.isAlive() || step >= this.maxSteps) {
            return false;
        }

        this.lastStep = step;
        BlockState state = this.stateAt(x, y, z);
        if (state == null || state.isAir()) {
            return true;
        }

        this.pos.set(x, y, z);
        VoxelShape shape = state.getEntityInsideCollisionShape(this.level, this.pos, this.entity);
        FluidState fluid = state.getFluidState();
        if (InsideBlockFastPath.needsVectors(shape, fluid)) {
            this.from = this.from == null ? new Vec3(this.fromX, this.fromY, this.fromZ) : this.from;
            this.to = this.to == null ? new Vec3(this.toX, this.toY, this.toZ) : this.to;
        }
        boolean far = this.dx * this.dx + this.dy * this.dy + this.dz * this.dz > InsideBlockFastPath.FAR_SQR;
        if (InsideBlockFastPath.touch(this.entity, this.level, this.pos, state, shape, fluid, this.from, this.to, far,
                this.minX, this.minY, this.minZ, this.maxX, this.maxY, this.maxZ, step, this.collector,
                this.visitedBlocks)) {
            this.chunkX = Integer.MIN_VALUE;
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

    /** Before the next movement. */
    void forgetVisited() {
        this.generation++;
        if (this.generation == 0) {
            Arrays.fill(this.visitedGenerations, 0);
            this.generation = 1;
        }
        this.visitedCount = 0;
        if (this.overflow != null) {
            this.overflow.clear();
        }
    }

    /** Returns whether a packed position is new in this movement. */
    boolean addVisited(long position) {
        if (this.overflow != null && !this.overflow.isEmpty()) {
            return this.overflow.add(position);
        }

        int slot = (int) HashCommon.mix(position) & VISITED_MASK;
        while (this.visitedGenerations[slot] == this.generation) {
            if (this.visitedPositions[slot] == position) {
                return false;
            }

            slot = (slot + 1) & VISITED_MASK;
        }
        if (this.visitedCount == VISITED_MAX_LOAD) {
            this.moveToOverflow();
            return this.overflow.add(position);
        }

        this.visitedGenerations[slot] = this.generation;
        this.visitedPositions[slot] = position;
        this.visitedCount++;
        return true;
    }

    private void moveToOverflow() {
        if (this.overflow == null) {
            this.overflow = new LongOpenHashSet(VISITED_CAPACITY * 2);
        }
        for (int i = 0; i < VISITED_CAPACITY; i++) {
            if (this.visitedGenerations[i] == this.generation) {
                this.overflow.add(this.visitedPositions[i]);
            }
        }
    }
}
