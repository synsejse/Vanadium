package com.synsenetwork.vanadium.entity;

import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkSource;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;

/**
 * Allocation-free exact DDA raycast for {@code LivingEntity.hasLineOfSight}.
 *
 * <p>Vanilla allocates two {@code Vec3} endpoints, {@code ClipContext}, {@code EntityCollisionContext}, a raycast hit
 * factory, {@code MutableBlockPos}, and on every unobstructed check (the common case) {@code BlockPos.containing} plus
 * {@code BlockHitResult.miss}. Because {@code hasLineOfSight} only asks whether any block or fluid clips the ray, this
 * executes the exact {@code BlockGetter.traverseBlocks} DDA in primitive registers, keeps the chunk and section across
 * consecutive steps, skips air and empty sections directly, tests full {@code Shapes.block()} cubes without
 * {@code Vec3}/{@code VoxelShape.findIndex} lambdas, and constructs {@code CollisionContext} or {@code Vec3} only when
 * a block that isn't air, or a partial one, is actually encountered.
 */
public final class LineOfSightFastPath {
    private static final double MAX_DISTANCE = 128;
    private static final double MAX_DISTANCE_SQR = MAX_DISTANCE * MAX_DISTANCE;

    /** {@code VoxelShape.clip} finds nothing on a ray shorter than this. */
    private static final double MIN_LENGTH_SQR = 1.0E-7;

    /** {@code BlockGetter.traverseBlocks} begins and ends this share of the ray beyond its ends. */
    private static final double OVERSHOOT = -1.0E-7;

    /** Whether a class of levels clips rays with {@code BlockGetter}'s own method. */
    private static final ClassValue<Boolean> DEFAULT_CLIP = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            try {
                return type.getMethod("clip", ClipContext.class).getDeclaringClass() == BlockGetter.class;
            } catch (NoSuchMethodException e) {
                throw new IllegalStateException(type + " is no BlockGetter", e);
            }
        }
    };

    private LineOfSightFastPath() {
    }

    public static boolean usesDefaultClip(Level level) {
        return DEFAULT_CLIP.get(level.getClass());
    }

    /** Between two entities in {@code level}, which {@link #usesDefaultClip}. */
    public static boolean hasLineOfSight(LivingEntity viewer, Level level, Entity target, ClipContext.Block block,
                                         ClipContext.Fluid fluid, double targetY) {
        double fromX = viewer.getX();
        double fromY = viewer.getEyeY();
        double fromZ = viewer.getZ();
        double toX = target.getX();
        double toZ = target.getZ();
        double dx = toX - fromX;
        double dy = targetY - fromY;
        double dz = toZ - fromZ;
        double lengthSqr = dx * dx + dy * dy + dz * dz;
        if (lengthSqr > MAX_DISTANCE_SQR && Math.sqrt(lengthSqr) > MAX_DISTANCE) {
            return false;
        }
        if (lengthSqr < MIN_LENGTH_SQR) {
            return true;
        }

        double startX = Mth.lerp(OVERSHOOT, fromX, toX);
        double startY = Mth.lerp(OVERSHOOT, fromY, targetY);
        double startZ = Mth.lerp(OVERSHOOT, fromZ, toZ);
        double rayX = Mth.lerp(OVERSHOOT, toX, fromX) - startX;
        double rayY = Mth.lerp(OVERSHOOT, targetY, fromY) - startY;
        double rayZ = Mth.lerp(OVERSHOOT, toZ, fromZ) - startZ;
        int stepX = Mth.sign(rayX);
        int stepY = Mth.sign(rayY);
        int stepZ = Mth.sign(rayZ);
        double tDeltaX = stepX == 0 ? Double.MAX_VALUE : stepX / rayX;
        double tDeltaY = stepY == 0 ? Double.MAX_VALUE : stepY / rayY;
        double tDeltaZ = stepZ == 0 ? Double.MAX_VALUE : stepZ / rayZ;
        double tMaxX = tDeltaX * (stepX > 0 ? 1 - Mth.frac(startX) : Mth.frac(startX));
        double tMaxY = tDeltaY * (stepY > 0 ? 1 - Mth.frac(startY) : Mth.frac(startY));
        double tMaxZ = tDeltaZ * (stepZ > 0 ? 1 - Mth.frac(startZ) : Mth.frac(startZ));

        ChunkSource chunks = level.getChunkSource();
        // The blocks of a debug level are in no section.
        boolean hasSections = !level.isDebug();
        boolean hitsFluids = fluid != ClipContext.Fluid.NONE;
        int minY = level.getMinY();
        int maxY = level.getMaxY();
        int minSectionY = level.getMinSectionY();

        // The chunk and section of the last block, and what the first block that isn't air needs.
        int chunkX = Integer.MIN_VALUE;
        int chunkZ = Integer.MIN_VALUE;
        LevelChunk chunk = null;
        int sectionIndex = -1;
        LevelChunkSection section = null;
        BlockPos.MutableBlockPos pos = null;
        CollisionContext context = null;
        Vec3 from = null;
        Vec3 to = null;

        int x = Mth.floor(startX);
        int y = Mth.floor(startY);
        int z = Mth.floor(startZ);
        while (true) {
            BlockState state = null;
            if (y >= minY && y <= maxY) {
                if (x >> 4 != chunkX || z >> 4 != chunkZ) {
                    chunkX = x >> 4;
                    chunkZ = z >> 4;
                    chunk = hasSections ? chunks.getChunkNow(chunkX, chunkZ) : null;
                    sectionIndex = -1;
                }

                if (chunk == null) {
                    pos = pos == null ? new BlockPos.MutableBlockPos() : pos;
                    state = level.getBlockState(pos.set(x, y, z));
                } else {
                    if ((y >> 4) - minSectionY != sectionIndex) {
                        sectionIndex = (y >> 4) - minSectionY;
                        section = chunk.getSections()[sectionIndex];
                    }
                    if (!section.hasOnlyAir()) {
                        state = section.getBlockState(x & 15, y & 15, z & 15);
                    }
                }
            }

            if (state != null && !state.isAir()) {
                pos = pos == null ? new BlockPos.MutableBlockPos() : pos;
                pos.set(x, y, z);
                context = context == null ? CollisionContext.of(viewer) : context;
                VoxelShape shape = block.get(state, level, pos, context);
                boolean cube = shape == Shapes.block();
                if (cube && clipsFullCube(x, y, z, fromX, fromY, fromZ, dx, dy, dz)) {
                    return false;
                }

                boolean partial = !cube && !shape.isEmpty();
                FluidState fluidState = state.getFluidState();
                boolean wet = hitsFluids && !fluidState.isEmpty() && fluid.canPick(fluidState);
                if (from == null && (partial || wet)) {
                    from = new Vec3(fromX, fromY, fromZ);
                    to = new Vec3(toX, targetY, toZ);
                }
                if (partial && shape.clip(from, to, pos) != null) {
                    return false;
                }
                if (wet && fluidState.getShape(level, pos).clip(from, to, pos) != null) {
                    return false;
                }
            }

            if (!(tMaxX <= 1 || tMaxY <= 1 || tMaxZ <= 1)) {
                return true;
            }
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
        }
    }

    /**
     * {@code Shapes.block().clip(from, to, pos) != null} for a ray of at least {@link #MIN_LENGTH_SQR}, in primitives:
     * {@code VoxelShape.clip} asks whether a point just behind the start is inside, and {@code AABB.clip} the rest.
     */
    static boolean clipsFullCube(int x, int y, int z, double fromX, double fromY, double fromZ,
                                 double dx, double dy, double dz) {
        double insetX = fromX + dx * 0.001 - x;
        double insetY = fromY + dy * 0.001 - y;
        double insetZ = fromZ + dz * 0.001 - z;
        return insetX >= 0 && insetX < 1 && insetY >= 0 && insetY < 1 && insetZ >= 0 && insetZ < 1
                || !Double.isNaN(InsideBlockFastPath.clipUnitBox(x, y, z, fromX, fromY, fromZ, dx, dy, dz));
    }
}
