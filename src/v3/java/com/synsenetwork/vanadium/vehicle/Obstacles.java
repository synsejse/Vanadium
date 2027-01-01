package com.synsenetwork.vanadium.vehicle;

import net.minecraft.core.Direction;
import net.minecraft.world.phys.AABB;

import java.util.List;

/** The boxes of other entities in a boat's way. Pure functions, for any thread. */
final class Obstacles {
    /** Vanilla's: overlaps up to this size don't count, in blocks. */
    static final double TOLERANCE = 1.0E-7;

    /** A boat that rests against something can overlap it by rounding, in blocks. */
    private static final double TOUCH_TOLERANCE = 1.0E-5;

    private static final Direction.Axis[] AXES = Direction.Axis.values();

    private Obstacles() {
    }

    /**
     * How far a box gets along an axis, as {@code Shapes.collide} has it. Something that the box is inside already
     * doesn't stop it.
     *
     * @param distance how far it would go, negative towards lower coordinates
     */
    static double clip(Direction.Axis axis, AABB box, List<AABB> obstacles, double distance) {
        for (int i = 0; i < obstacles.size(); i++) {
            if (Math.abs(distance) < TOLERANCE) {
                return 0.0;
            }
            AABB obstacle = obstacles.get(i);
            if (!isInLine(axis, box, obstacle)) {
                continue;
            }

            if (distance > 0.0) {
                double free = obstacle.min(axis) - box.max(axis);
                distance = free >= -TOLERANCE ? Math.min(distance, free) : distance;
            } else {
                double free = obstacle.max(axis) - box.min(axis);
                distance = free <= TOLERANCE ? Math.max(distance, free) : distance;
            }
        }
        return distance;
    }

    /** Whether they would meet if one moved along the axis. */
    private static boolean isInLine(Direction.Axis axis, AABB box, AABB obstacle) {
        for (Direction.Axis other : AXES) {
            if (other != axis && (box.max(other) - TOLERANCE <= obstacle.min(other)
                    || box.min(other) + TOLERANCE >= obstacle.max(other))) {
                return false;
            }
        }
        return true;
    }

    /** Whether the box touches none of them: {@code CollisionGetter.noEntityCollision}. */
    static boolean isFree(AABB box, List<AABB> obstacles) {
        AABB reach = box.inflate(TOLERANCE);
        for (int i = 0; i < obstacles.size(); i++) {
            if (obstacles.get(i).intersects(reach)) {
                return false;
            }
        }
        return true;
    }

    /** Whether a move ends in something that it didn't begin in. */
    static boolean isEntered(AABB from, AABB to, List<AABB> obstacles) {
        AABB begin = from.deflate(TOUCH_TOLERANCE);
        AABB end = to.deflate(TOUCH_TOLERANCE);
        for (int i = 0; i < obstacles.size(); i++) {
            AABB obstacle = obstacles.get(i);
            if (obstacle.intersects(end) && !obstacle.intersects(begin)) {
                return true;
            }
        }
        return false;
    }
}
