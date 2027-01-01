package com.synsenetwork.vanadium.mob;

import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.Arrays;
import java.util.List;

/**
 * Finds a way over dry ground for a body, in slices of a bounded size. Like vanilla's {@code PathFinder} it prefers
 * places near the goal to the shortest way, is there one block before it, and otherwise goes as near as it can get.
 * What it knows after a slice is a {@link MobRoute.Search}, and nothing else of it counts in the next one.
 *
 * <p>Keeps buffers between calls: one per worker, used by one thread at a time.
 */
final class PathSearch {
    /** From so many places one search goes on at most, and one slice of it. Chosen, not measured. */
    static final int MAX_VISITS = 256;
    static final int VISITS_PER_SLICE = 32;

    /** So many places a search finds at most, which bounds what a body holds: 19 bytes for each. */
    private static final int MAX_PLACES = 512;

    /** The longest way, in blocks. */
    private static final float MAX_LENGTH = 24.0F;
    /** How far above or below the beginning a way goes at most, in blocks. */
    private static final int MAX_CLIMB = 8;

    /** How far from the middle of the body's range a way goes, along x and z, so that the body also stops in it. */
    private static final double REACH = HostInput.RANGE - 1.0;

    /** Vanilla's weight of the distance to the goal, which makes a search go straight for it. */
    private static final float DISTANCE_WEIGHT = 1.5F;
    /** How much nearer to the goal a way has to lead that doesn't get there, in blocks. */
    private static final float MIN_GAIN = 1.0F;

    /** Along x and z, the four straight steps. The diagonal ones are each of them together with the one after it. */
    private static final int[] STEP_X = {1, 0, -1, 0};
    private static final int[] STEP_Z = {0, 1, 0, -1};
    private static final int STRAIGHT_STEPS = STEP_X.length;

    /** Of a packed place: x, z and y relative to the beginning. */
    private static final int XZ_BITS = 8;
    private static final int XZ_OFFSET = 1 << XZ_BITS - 1;
    private static final int Y_OFFSET = MAX_CLIMB;

    private final WalkableSteps steps;

    private int goalX;
    private int goalZ;
    private int originX;
    private int originY;
    private int originZ;
    private int visits;

    /** The places that were found, {@link #count} of them, as in {@link MobRoute.Search}. */
    private final int[] cells = new int[MAX_PLACES];
    private final double[] heights = new double[MAX_PLACES];
    private final float[] costs = new float[MAX_PLACES];
    private final short[] cameFrom = new short[MAX_PLACES];
    private final boolean[] closed = new boolean[MAX_PLACES];
    private int count;

    /** How far each place is from the goal, in blocks. */
    private final float[] distances = new float[MAX_PLACES];
    private final Int2IntOpenHashMap indices = new Int2IntOpenHashMap(MAX_PLACES);

    /** How high each step from one place leads, first the straight ones, then the diagonal ones. NaN for none. */
    private final double[] landings = new double[2 * STRAIGHT_STEPS];

    /** @param steps which reads the terrain while a search is under way */
    PathSearch(WalkableSteps steps) {
        this.steps = steps;
        this.indices.defaultReturnValue(-1);
    }

    /**
     * Does the first slice of a search from where the body stands. Returns a path, a search to go on with, or null if
     * no way leads nearer to the target.
     */
    @Nullable MobRoute begin(MobBody body, double targetX, double targetZ, HostInput input) {
        Vec3 position = body.pose().position();
        this.goalX = Mth.floor(targetX);
        this.goalZ = Mth.floor(targetZ);
        this.originX = Mth.floor(position.x);
        this.originY = Mth.floor(position.y + GroundTable.TOUCH_TOLERANCE);
        this.originZ = Mth.floor(position.z);
        this.visits = 0;
        this.count = 0;
        this.indices.clear();
        this.add(this.originX, position.y, this.originZ, 0.0F, -1);
        return this.goOn(null, body.traits(), input);
    }

    /** Does the next slice. Returns the same as {@link #begin}, or {@code search} itself if terrain is missing. */
    @Nullable MobRoute resume(MobRoute.Search search, MobTraits traits, HostInput input) {
        this.goalX = search.goalX();
        this.goalZ = search.goalZ();
        this.originX = search.originX();
        this.originY = search.originY();
        this.originZ = search.originZ();
        this.visits = search.visits();
        this.count = search.cells().length;
        System.arraycopy(search.cells(), 0, this.cells, 0, this.count);
        System.arraycopy(search.heights(), 0, this.heights, 0, this.count);
        System.arraycopy(search.costs(), 0, this.costs, 0, this.count);
        System.arraycopy(search.cameFrom(), 0, this.cameFrom, 0, this.count);
        System.arraycopy(search.closed(), 0, this.closed, 0, this.count);

        this.indices.clear();
        for (int i = 0; i < this.count; i++) {
            this.indices.put(this.cells[i], i);
            this.distances[i] = this.distanceToGoal(this.cells[i]);
        }
        return this.goOn(search, traits, input);
    }

    /** @param before what the slice began with, null for nothing */
    private @Nullable MobRoute goOn(MobRoute.@Nullable Search before, MobTraits traits, HostInput input) {
        for (int i = 0; i < VISITS_PER_SLICE; i++) {
            int place = this.nextPlace();
            if (place < 0 || this.visits == MAX_VISITS) {
                int nearest = this.nearestPlace();
                return this.distances[nearest] < this.distances[0] - MIN_GAIN ? this.pathTo(nearest) : null;
            }
            if (this.isAtGoal(place)) {
                return place == 0 ? null : this.pathTo(place);
            }
            if (!this.visit(place, traits, input)) {
                break;
            }
        }

        if (before != null && before.visits() == this.visits) {
            return before;
        }
        return new MobRoute.Search(this.goalX, this.goalZ, this.originX, this.originY, this.originZ, this.visits,
                Arrays.copyOf(this.cells, this.count), Arrays.copyOf(this.heights, this.count),
                Arrays.copyOf(this.costs, this.count), Arrays.copyOf(this.cameFrom, this.count),
                Arrays.copyOf(this.closed, this.count));
    }

    /**
     * The open place that looks best, or -1 if there is none. Goes through all: that is little next to the terrain that
     * a visit reads, and it leaves no order to hand on to the next slice. Of equal ones, the first that was found.
     */
    private int nextPlace() {
        int best = -1;
        float bestTotal = Float.MAX_VALUE;
        for (int i = 0; i < this.count; i++) {
            float total = this.costs[i] + DISTANCE_WEIGHT * this.distances[i];
            if (!this.closed[i] && total < bestTotal) {
                best = i;
                bestTotal = total;
            }
        }
        return best;
    }

    private int nearestPlace() {
        int nearest = 0;
        for (int i = 1; i < this.count; i++) {
            if (this.distances[i] < this.distances[nearest]) {
                nearest = i;
            }
        }
        return nearest;
    }

    private boolean isAtGoal(int place) {
        int cell = this.cells[place];
        return Math.abs(this.blockX(cell) - this.goalX) + Math.abs(this.blockZ(cell) - this.goalZ) <= 1;
    }

    /**
     * Adds what a body can reach from a place in one step. Returns false if terrain is missing, and then has changed
     * nothing.
     */
    private boolean visit(int place, MobTraits traits, HostInput input) {
        int blockX = this.blockX(this.cells[place]);
        int blockZ = this.blockZ(this.cells[place]);
        double y = this.heights[place];
        for (int i = 0; i < STRAIGHT_STEPS; i++) {
            this.landings[i] = isInReach(input, blockX + STEP_X[i], blockZ + STEP_Z[i])
                    ? this.steps.step(traits, blockX, y, blockZ, STEP_X[i], STEP_Z[i]) : Double.NaN;
            if (this.steps.isMissing()) {
                return false;
            }
        }
        for (int i = 0; i < STRAIGHT_STEPS; i++) {
            int other = (i + 1) % STRAIGHT_STEPS;
            // Both blocks beside the diagonal have to be level, as WalkableSteps wants it for the whole step.
            double landing = Double.NaN;
            if (WalkableSteps.isSame(this.landings[i], y) && WalkableSteps.isSame(this.landings[other], y)) {
                landing = this.steps.step(traits, blockX + STEP_X[i], y, blockZ + STEP_Z[i], STEP_X[other],
                        STEP_Z[other]);
            }
            if (this.steps.isMissing()) {
                return false;
            }
            this.landings[STRAIGHT_STEPS + i] = WalkableSteps.isSame(landing, y) ? landing : Double.NaN;
        }

        this.closed[place] = true;
        this.visits++;
        for (int i = 0; i < STRAIGHT_STEPS; i++) {
            int other = (i + 1) % STRAIGHT_STEPS;
            this.add(blockX + STEP_X[i], this.landings[i], blockZ + STEP_Z[i], this.costs[place] + 1.0F, place);
            this.add(blockX + STEP_X[i] + STEP_X[other], this.landings[STRAIGHT_STEPS + i],
                    blockZ + STEP_Z[i] + STEP_Z[other], this.costs[place] + Mth.SQRT_OF_TWO, place);
        }
        return true;
    }

    /** Notes a place, or a shorter way to one that is still open. Ignores NaN and what is too far away. */
    private void add(int blockX, double y, int blockZ, float cost, int from) {
        int x = blockX - this.originX;
        int z = blockZ - this.originZ;
        int climb = Mth.floor(y + GroundTable.TOUCH_TOLERANCE) - this.originY;
        if (Double.isNaN(y) || cost > MAX_LENGTH || Math.abs(climb) > MAX_CLIMB) {
            return;
        }

        int cell = (climb + Y_OFFSET << XZ_BITS | z + XZ_OFFSET) << XZ_BITS | x + XZ_OFFSET;
        int index = this.indices.get(cell);
        if (index < 0) {
            if (this.count == MAX_PLACES) {
                return;
            }
            index = this.count++;
            this.indices.put(cell, index);
            this.cells[index] = cell;
            this.closed[index] = false;
            this.distances[index] = this.distanceToGoal(cell);
        } else if (this.closed[index] || cost >= this.costs[index]) {
            return;
        }
        this.heights[index] = y;
        this.costs[index] = cost;
        this.cameFrom[index] = (short) from;
    }

    private MobRoute.Path pathTo(int place) {
        int length = 0;
        for (int i = place; i >= 0; i = this.cameFrom[i]) {
            length++;
        }

        Vec3[] points = new Vec3[length];
        for (int i = place; i >= 0; i = this.cameFrom[i]) {
            int cell = this.cells[i];
            points[--length] = new Vec3(this.blockX(cell) + 0.5, this.heights[i], this.blockZ(cell) + 0.5);
        }
        return new MobRoute.Path(List.of(points), 1);
    }

    /** Whether a body can stop in the middle of a block before it leaves its range. */
    private static boolean isInReach(HostInput input, int blockX, int blockZ) {
        return Math.abs(blockX + 0.5 - input.centerX()) <= REACH
                && Math.abs(blockZ + 0.5 - input.centerZ()) <= REACH;
    }

    private float distanceToGoal(int cell) {
        return Mth.sqrt(Mth.square((float) (this.blockX(cell) - this.goalX))
                + Mth.square((float) (this.blockZ(cell) - this.goalZ)));
    }

    private int blockX(int cell) {
        return (cell & (1 << XZ_BITS) - 1) - XZ_OFFSET + this.originX;
    }

    private int blockZ(int cell) {
        return (cell >> XZ_BITS & (1 << XZ_BITS) - 1) - XZ_OFFSET + this.originZ;
    }
}
