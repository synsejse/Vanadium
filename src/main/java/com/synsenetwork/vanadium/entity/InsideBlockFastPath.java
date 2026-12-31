package com.synsenetwork.vanadium.entity;

import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.InsideBlockEffectApplier;

import java.util.List;

/**
 * {@code Entity.checkInsideBlocks} by the thread's {@link InsideBlockSweep}. For the movements of a crowd vanilla's own
 * code takes 2.7 times as long and leaves 1.7 KB of garbage per check instead of 32 bytes (one thread of a Ryzen 5
 * 9600X, 2026-12-31).
 */
public final class InsideBlockFastPath {
    /** {@code AABB.clip}'s tolerance. */
    private static final double CLIP_EPSILON = 1.0E-7;

    private InsideBlockFastPath() {
    }

    /**
     * @param visitedBlocks the entity's own set, empty before and after
     * @param defaultBox    whether the entity's class leaves {@code makeBoundingBox(Vec3)} as {@code Entity} has it
     */
    public static void checkInsideBlocks(Entity entity, List<Entity.Movement> movements,
                                         InsideBlockEffectApplier.StepBasedCollector collector, LongSet visitedBlocks,
                                         boolean defaultBox) {
        InsideBlockSweep sweep = InsideBlockSweep.borrow();
        try {
            sweep.begin(entity, collector, visitedBlocks, defaultBox);
            int count = movements.size();
            for (int i = 0; i < count; i++) {
                sweep.check(movements.get(i));
            }
        } finally {
            sweep.release();
        }
        visitedBlocks.clear();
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
