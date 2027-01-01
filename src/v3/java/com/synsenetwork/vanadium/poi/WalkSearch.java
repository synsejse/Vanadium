package com.synsenetwork.vanadium.poi;

import com.synsenetwork.vanadium.terrain.TerrainView;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.pathfinder.BinaryHeap;
import net.minecraft.world.level.pathfinder.Node;
import org.jspecify.annotations.Nullable;

import java.util.List;

/**
 * Vanilla's search for a path to the nearest of some goals, in slices of a bounded size. Slices may see different
 * terrain: whoever uses the way checks it as a whole. Used by one thread at a time.
 */
final class WalkSearch {
    /** From so many places one slice goes on at most. Chosen, not measured. */
    static final int VISITS_PER_SLICE = 32;

    /** Vanilla's weight of the distance to the goal. */
    private static final float DISTANCE_WEIGHT = 1.5F;

    private final WalkSteps steps;
    private final Walker walker;
    private final List<BlockPos> goals;
    private final int reach;

    private final BinaryHeap open = new BinaryHeap();
    private final Node[] neighbours = new Node[WalkSteps.MAX_NEIGHBOURS];

    /** Null until its terrain is there. */
    private @Nullable Node start;

    /** The place nearest to a goal so far, the first of several. Null until the start is there. */
    private @Nullable Node nearest;
    private int nearestGoal;
    private float nearestDistance = Float.MAX_VALUE;

    private int visits;
    private @Nullable FoundWay way;

    /**
     * @param goals at least one
     * @param reach how near the villager has to get, in blocks along the axes together
     */
    WalkSearch(WalkSteps steps, Walker walker, List<BlockPos> goals, int reach) {
        this.steps = steps;
        this.walker = walker;
        this.goals = goals;
        this.reach = reach;
    }

    /** Does the next slice. Returns whether the search is over, and not to be advanced any more. */
    boolean advance(TerrainView terrain) {
        this.steps.begin(terrain);
        try {
            if (this.start == null && !this.begin()) {
                return false;
            }
            for (int i = 0; i < VISITS_PER_SLICE; i++) {
                if (this.open.isEmpty() || this.visits == this.walker.maxVisits()) {
                    return true;
                }

                Node place = this.open.peek();
                int goal = this.goalAt(place);
                if (goal >= 0) {
                    this.way = wayTo(place, goal);
                    return true;
                }
                if (!this.visit(place)) {
                    return false;
                }
            }
            return false;
        } finally {
            this.steps.end();
        }
    }

    /** Whether the last slice ended at missing terrain. */
    boolean isWaiting() {
        return this.steps.isMissing();
    }

    /** Once the search is over. Null if no goal can be reached. */
    @Nullable FoundWay way() {
        return this.way;
    }

    /**
     * Once the search is over: {@link #way}, or if there is none the one to the place nearest to a goal, which vanilla
     * walks to instead.
     */
    FoundWay nearestWay() {
        if (this.way != null) {
            return this.way;
        }
        if (this.nearest == null) {
            throw new IllegalStateException("the search isn't over");
        }
        return wayTo(this.nearest, this.nearestGoal);
    }

    private boolean begin() {
        Node start = this.steps.start();
        if (start == null) {
            return false;
        }
        start.f = this.distanceToGoal(start);
        this.open.insert(start);
        this.start = start;
        return true;
    }

    /** Index of the goal that is in reach from there, or -1. */
    private int goalAt(Node place) {
        for (int i = 0; i < this.goals.size(); i++) {
            if (place.distanceManhattan(this.goals.get(i)) <= this.reach) {
                return i;
            }
        }
        return -1;
    }

    /** Goes on from the first open place. Returns false if terrain is missing, and then has changed nothing. */
    private boolean visit(Node place) {
        int count = place.distanceTo(this.start) < this.walker.maxLength()
                ? this.steps.neighbours(this.neighbours, place) : 0;
        if (this.steps.isMissing()) {
            return false;
        }

        this.open.pop();
        place.closed = true;
        this.visits++;
        for (int i = 0; i < count; i++) {
            Node next = this.neighbours[i];
            float distance = place.distanceTo(next);
            float cost = place.g + distance + next.costMalus;
            next.walkedDistance = place.walkedDistance + distance;
            if (next.walkedDistance >= this.walker.maxLength() || next.inOpenSet() && cost >= next.g) {
                continue;
            }

            next.cameFrom = place;
            next.g = cost;
            next.h = this.distanceToGoal(next) * DISTANCE_WEIGHT;
            if (next.inOpenSet()) {
                this.open.changeCost(next, next.g + next.h);
            } else {
                next.f = next.g + next.h;
                this.open.insert(next);
            }
        }
        return true;
    }

    /** In blocks, to the nearest goal. Notes the place if none was nearer. */
    private float distanceToGoal(Node place) {
        float shortest = Float.MAX_VALUE;
        for (int i = 0; i < this.goals.size(); i++) {
            float distance = place.distanceTo(this.goals.get(i));
            shortest = Math.min(shortest, distance);
            if (distance < this.nearestDistance) {
                this.nearest = place;
                this.nearestGoal = i;
                this.nearestDistance = distance;
            }
        }
        return shortest;
    }

    private static FoundWay wayTo(Node end, int goal) {
        int length = 0;
        for (Node place = end; place != null; place = place.cameFrom) {
            length++;
        }
        long[] places = new long[length];
        for (Node place = end; place != null; place = place.cameFrom) {
            places[--length] = BlockPos.asLong(place.x, place.y, place.z);
        }
        return new FoundWay(goal, places);
    }
}
