package com.synsenetwork.vanadium.mob;

import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;

import java.util.List;

/**
 * How a body gets to where it strolls when it can't walk there in a straight line. Part of its published
 * {@link MobIntent}, so that any worker can go on with it, and a turn that fails leaves nothing of what it made.
 * Immutable. Any thread.
 */
sealed interface MobRoute {
    /**
     * A search that goes on in the body's next turn: what {@link PathSearch} needs to fill its buffers again. Nobody
     * changes the arrays. Each but the origin has an element per place that was found.
     *
     * @param goalX    block coordinates of where it searches to, as {@code goalZ}
     * @param originX  block coordinates of where it began, as the other two
     * @param visits   how many places it has gone on from so far
     * @param cells    the places, packed relative to the origin
     * @param heights  where the body's feet are there, as absolute y coordinates
     * @param costs    how far it is from the beginning, in blocks
     * @param cameFrom the index of the place before, -1 for the first
     * @param closed   whether the search has gone on from there
     */
    record Search(int goalX, int goalZ, int originX, int originY, int originZ, int visits, int[] cells,
                  double[] heights, float[] costs, short[] cameFrom, boolean[] closed) implements MobRoute {
    }

    /**
     * A way that was found. Each step leads to a neighbouring block, also diagonally, and was possible when the search
     * looked at it.
     *
     * @param points where the body's feet are to be; the first is the middle of the block where the search began
     * @param next   index of the point that the body walks to, from 1
     */
    record Path(List<Vec3> points, int next) implements MobRoute {
        /** How far before a point the body turns to the next one, in blocks. */
        private static final double TURNING_DISTANCE = 0.2;

        /**
         * How far from a step the body may be, in blocks. At its beginning it is somewhere in the first block, half a
         * block from the middle along both axes at most.
         */
        private static final double MAX_DISTANCE = 0.75;

        /** How far before itself the body looks along a step to get back to its line, in blocks. */
        private static final double LOOK_AHEAD = 0.4;

        Vec3 from() {
            return this.points.get(this.next - 1);
        }

        Vec3 to() {
            return this.points.get(this.next);
        }

        boolean isLastStep() {
            return this.next == this.points.size() - 1;
        }

        Path afterStep() {
            return new Path(this.points, this.next + 1);
        }

        /** Whether a body there has done the step, also if it was too fast to stop at its end. */
        boolean hasReached(Vec3 position) {
            return this.along(position) >= this.length() - TURNING_DISTANCE;
        }

        /** Where the body walks to: a little further along the step, so that it gets through gaps of its own size. */
        Vec3 ahead(Vec3 position) {
            double part = Math.clamp((this.along(position) + LOOK_AHEAD) / this.length(), 0.0, 1.0);
            return this.from().lerp(this.to(), part);
        }

        /**
         * Whether something has pushed the body to where nobody knows that it can go on.
         *
         * @param tolerance how far above or below the step it may stand, in blocks
         */
        boolean isAstray(Vec3 position, double tolerance) {
            Vec3 from = this.from();
            Vec3 to = this.to();
            double along = this.along(position);
            return along < -MAX_DISTANCE || along > this.length() + MAX_DISTANCE || this.beside(position) > MAX_DISTANCE
                    || position.y < Math.min(from.y, to.y) - tolerance
                    || position.y > Math.max(from.y, to.y) + tolerance;
        }

        /** How far along the step the position is, in blocks. */
        private double along(Vec3 position) {
            Vec3 from = this.from();
            Vec3 to = this.to();
            return ((position.x - from.x) * (to.x - from.x) + (position.z - from.z) * (to.z - from.z)) / this.length();
        }

        /** How far beside the line of the step the position is, in blocks. */
        double beside(Vec3 position) {
            Vec3 from = this.from();
            Vec3 to = this.to();
            return Math.abs((position.x - from.x) * (to.z - from.z) - (position.z - from.z) * (to.x - from.x))
                    / this.length();
        }

        private double length() {
            Vec3 from = this.from();
            Vec3 to = this.to();
            return Math.sqrt(Mth.square(to.x - from.x) + Mth.square(to.z - from.z));
        }
    }
}
