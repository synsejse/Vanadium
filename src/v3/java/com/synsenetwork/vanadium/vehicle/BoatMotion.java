package com.synsenetwork.vanadium.vehicle;

import com.synsenetwork.vanadium.terrain.MotionResult;
import com.synsenetwork.vanadium.terrain.MotionSolver;
import com.synsenetwork.vanadium.terrain.ShapeDependence;
import com.synsenetwork.vanadium.terrain.TerrainView;
import net.minecraft.core.Direction;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.vehicle.boat.AbstractBoat;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.List;

/**
 * Moves a boat that nobody steers by one tick, as {@code AbstractBoat.tick} does on the server: currents, buoyancy,
 * friction, gravity and collisions. Its riders' seats go with it. Changes nothing but its own buffers: one per worker.
 */
final class BoatMotion {
    /** In blocks per tick. */
    private static final double GRAVITY = 0.04;

    /** What water and air leave of a boat's speed sideways, per tick. */
    private static final float DRAG = 0.9F;
    /** The same for its speed upwards while water lifts it. */
    private static final double LIFTED_DRAG = 0.75;
    private static final double LIFT = GRAVITY / 0.65;

    /** Where vanilla puts the top of a boat that falls into water, above the surface, in blocks. */
    private static final double TOP_ABOVE_SURFACE = 0.101;

    /** Vanilla moves faster boats itself, which can pass water without touching it. In blocks per tick. */
    private static final double MAX_SPEED = 1.0;

    /** Vanilla doesn't move an entity by less than this, in square blocks. */
    private static final double MIN_MOVE_SQUARED = 1.0E-7;

    /** How deep under it a block can change how an entity moves, in blocks. */
    private static final double INFLUENCE_DEPTH = 0.500001F;

    /** Vanilla's order of the axes: the longer way along the ground first. */
    private static final Direction.Axis[] X_FIRST = {Direction.Axis.Y, Direction.Axis.X, Direction.Axis.Z};
    private static final Direction.Axis[] Z_FIRST = {Direction.Axis.Y, Direction.Axis.Z, Direction.Axis.X};

    private final BoatSurroundings surroundings;
    private final MotionSolver solver = new MotionSolver();

    BoatMotion(BoatBlocks blocks) {
        this.surroundings = new BoatSurroundings(blocks);
    }

    /**
     * The tree after one turn, {@linkplain VehicleTree#handBack handed back} if it would come to something that only
     * vanilla can do, or null if it can't have its turn yet: terrain is missing, or the server thread has to let the
     * boat go further.
     *
     * @param slot the turn's, which is later than the tree's last
     */
    @Nullable VehicleTree advance(VehicleTree tree, VehicleInput input, TerrainView terrain, long slot) {
        this.surroundings.begin(terrain);
        try {
            VehicleTree next = this.move(tree, input, terrain, slot);
            if (this.surroundings.isMissing()) {
                return null;
            }
            return this.surroundings.isUnsupported() ? tree.handBack() : next;
        } finally {
            this.surroundings.end();
        }
    }

    private @Nullable VehicleTree move(VehicleTree tree, VehicleInput input, TerrainView terrain, long slot) {
        BoatTraits traits = tree.traits();
        BoatPose pose = tree.pose();
        Vec3 position = pose.position();
        AABB box = traits.box(position);
        AbstractBoat.Status status = this.surroundings.status(box);
        if (status == AbstractBoat.Status.UNDER_WATER || status == AbstractBoat.Status.UNDER_FLOWING_WATER) {
            // It throws its riders out after a while.
            return tree.handBack();
        }

        Vec3 velocity = this.surroundings.pushedByCurrent(box,
                pose.velocity().add(input.impulse().subtract(tree.impulse())));
        double fallDistance = this.surroundings.touchesWater() ? 0.0 : pose.fallDistance();
        if (pose.status() == AbstractBoat.Status.IN_AIR && status == AbstractBoat.Status.IN_WATER) {
            float surface = this.surroundings.surfaceAbove(box, pose.lastVerticalSpeed());
            double targetY = surface - traits.height() + TOP_ABOVE_SURFACE;
            AABB floating = box.move(0.0, targetY - position.y, 0.0);
            if (this.surroundings.isFree(floating) && Obstacles.isFree(floating, input.obstacles())) {
                position = new Vec3(position.x, targetY, position.z);
                box = traits.box(position);
                velocity = velocity.multiply(1.0, 0.0, 1.0);
            }
        } else {
            velocity = this.slowed(status, position, traits.height(), velocity);
        }

        // Written so that NaN is handed back, too.
        if (!(velocity.lengthSqr() <= MAX_SPEED * MAX_SPEED)) {
            return tree.handBack();
        }
        AABB sweep = box.expandTowards(velocity);
        if (!input.covers(sweep)) {
            return null;
        }
        this.surroundings.examine(sweep.expandTowards(0.0, -INFLUENCE_DEPTH, 0.0));

        MotionResult result = this.collide(terrain, box, sweep, velocity, input.obstacles());
        if (result instanceof MotionResult.MissingTerrain) {
            return null;
        }
        if (!(result instanceof MotionResult.Moved moved) || moved.dependence() == ShapeDependence.ANY_ENTITY) {
            return tree.handBack();
        }
        return tree.advanced(this.settle(pose, status, position, velocity, moved.displacement(), fallDistance),
                input.impulse(), slot);
    }

    /** {@code AbstractBoat.floatBoat} for a boat that hasn't just come into water. */
    private Vec3 slowed(AbstractBoat.Status status, Vec3 position, float height, Vec3 velocity) {
        float drag = status == AbstractBoat.Status.ON_LAND ? this.surroundings.friction() : DRAG;
        double y = velocity.y - GRAVITY;
        if (status == AbstractBoat.Status.IN_WATER) {
            double buoyancy = (this.surroundings.waterLevel() - position.y) / height;
            if (buoyancy > 0.0) {
                y = (y + buoyancy * LIFT) * LIFTED_DRAG;
            }
        }
        return new Vec3(velocity.x * drag, y, velocity.z * drag);
    }

    /** How far the boat gets among blocks and entities, which vanilla asks together, one axis after the other. */
    private MotionResult collide(TerrainView terrain, AABB box, AABB sweep, Vec3 velocity, List<AABB> obstacles) {
        if (Obstacles.isFree(sweep, obstacles)) {
            return this.solver.solve(terrain, box, velocity, 0.0F, false);
        }

        Vec3 moved = Vec3.ZERO;
        ShapeDependence dependence = ShapeDependence.NONE;
        for (Direction.Axis axis : Math.abs(velocity.x) < Math.abs(velocity.z) ? Z_FIRST : X_FIRST) {
            AABB reached = box.move(moved);
            double distance = Obstacles.clip(axis, reached, obstacles, velocity.get(axis));
            MotionResult result = this.solver.solve(terrain, reached, Vec3.ZERO.with(axis, distance), 0.0F, false);
            if (!(result instanceof MotionResult.Moved step)) {
                return result;
            }
            moved = moved.add(step.displacement());
            if (step.dependence().compareTo(dependence) > 0) {
                dependence = step.dependence();
            }
        }
        return new MotionResult.Moved(moved, dependence);
    }

    /**
     * What {@code Entity.move} leaves behind.
     *
     * @param velocity what the boat wanted to move by
     * @param moved    how far it got
     */
    private BoatPose settle(BoatPose before, AbstractBoat.Status status, Vec3 position, Vec3 velocity, Vec3 moved,
                            double fallDistance) {
        double movedSquared = moved.lengthSqr();
        Vec3 end = movedSquared > MIN_MOVE_SQUARED || velocity.lengthSqr() - movedSquared < MIN_MOVE_SQUARED
                ? position.add(moved)
                : position;
        boolean blockedX = !Mth.equal(velocity.x, moved.x);
        boolean blockedZ = !Mth.equal(velocity.z, moved.z);
        boolean blockedY = velocity.y != moved.y;
        boolean onGround = blockedY && velocity.y < 0.0;

        double fallen = fallDistance;
        if (onGround) {
            fallen = 0.0;
        } else if (moved.y < 0.0
                && !this.surroundings.isWater(Mth.floor(end.x), Mth.floor(end.y) - 1, Mth.floor(end.z))) {
            fallen -= (float) moved.y;
        }

        Vec3 remaining = new Vec3(blockedX ? 0.0 : velocity.x, blockedY ? 0.0 : velocity.y,
                blockedZ ? 0.0 : velocity.z);
        return new BoatPose(end, remaining, before.yRot(), before.xRot(), onGround, blockedX || blockedZ, fallen,
                status, velocity.y);
    }
}
