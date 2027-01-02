package com.synsenetwork.vanadium.drop;

import com.synsenetwork.vanadium.terrain.MotionResult;
import com.synsenetwork.vanadium.terrain.MotionSolver;
import com.synsenetwork.vanadium.terrain.ShapeDependence;
import com.synsenetwork.vanadium.terrain.TerrainView;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

/**
 * Gives an item on dry ground or in the air one tick, as {@code ItemEntity.tick} does on the server: gravity,
 * collisions, friction, its age and its pickup delay. Changes nothing but its own buffers: one per worker.
 */
public final class DropMotion {
    /** In blocks per tick. */
    private static final double GRAVITY = 0.04;

    /** What the air leaves of an item's speed, per tick. */
    private static final float AIR_DRAG = 0.98F;

    /** An item that lies still only moves in one of so many ticks. */
    private static final int REST_INTERVAL = 4;

    /** Up to this speed sideways it lies still, in square blocks per tick. */
    private static final double MAX_REST_SPEED_SQUARED = 1.0E-5F;

    /** Vanilla moves faster items itself, in blocks per tick. One that falls for long gets to 1.96. */
    public static final double MAX_SPEED = 3.0;

    /** Vanilla doesn't move an entity by less than this, in square blocks. */
    private static final double MIN_MOVE_SQUARED = 1.0E-7;

    private final DropGround ground = new DropGround();
    private final MotionSolver solver = new MotionSolver();

    /**
     * The item after one turn, {@linkplain DropState#handBack handed back} if it would come to something that only
     * vanilla can do, or null if it can't have its turn yet: terrain is missing, or the server thread has to let it go
     * further.
     *
     * @param blocks the same for the whole turn, also if the tags are reloaded meanwhile
     * @param slot   the turn's, which is later than the item's last
     */
    @Nullable DropState advance(DropState drop, DropRange range, DropBlocks blocks, TerrainView terrain,
                                long slot) {
        this.ground.begin(blocks, terrain);
        try {
            DropState next = this.tick(drop, range, terrain, slot);
            if (this.ground.isMissing()) {
                return null;
            }
            return this.ground.isUnsupported() ? drop.handBack() : next;
        } finally {
            this.ground.end();
        }
    }

    private @Nullable DropState tick(DropState drop, DropRange range, TerrainView terrain, long slot) {
        DropPose pose = drop.pose();
        AABB box = drop.size().box(pose.position());
        DropEvidence evidence = drop.evidence();
        boolean isKnown = evidence != null && evidence.isCurrent(terrain);
        if (!isKnown && this.ground.holdsFast(box)) {
            return drop.handBack();
        }

        int ticks = drop.ticks() + 1;
        Vec3 velocity = pose.velocity().add(0.0, -GRAVITY, 0.0);
        boolean isResting = pose.onGround() && velocity.horizontalDistanceSqr() <= MAX_REST_SPEED_SQUARED
                && ticks % REST_INTERVAL != 0;
        if (isResting) {
            if (!isKnown) {
                evidence = this.ground.survey(box, box, pose.position(), true, Vec3.ZERO);
            }
            DropPose next = new DropPose(pose.position(), velocity, true, pose.blocked(), pose.fallDistance());
            return new DropState(drop.size(), next, drop.timers().advance(), drop.landings(), drop.landedFrom(),
                    ticks, evidence, slot, false);
        }

        // Written so that NaN is handed back, too.
        if (!(velocity.lengthSqr() <= MAX_SPEED * MAX_SPEED)) {
            return drop.handBack();
        }
        if (!range.covers(box.expandTowards(velocity))) {
            return null;
        }
        MotionResult result = this.solver.solve(terrain, box, velocity, 0.0F, pose.onGround());
        if (result instanceof MotionResult.MissingTerrain) {
            return null;
        }
        if (!(result instanceof MotionResult.Moved moved) || moved.dependence() == ShapeDependence.ANY_ENTITY) {
            return drop.handBack();
        }
        return this.settle(drop, box, velocity, moved.displacement(), ticks, slot);
    }

    /**
     * What {@code Entity.move} and the rest of the item's tick leave behind.
     *
     * @param velocity what the item wanted to move by
     * @param moved    how far it got
     */
    private DropState settle(DropState drop, AABB box, Vec3 velocity, Vec3 moved, int ticks, long slot) {
        DropPose pose = drop.pose();
        double movedSquared = moved.lengthSqr();
        Vec3 position = pose.position();
        if (movedSquared > MIN_MOVE_SQUARED || velocity.lengthSqr() - movedSquared < MIN_MOVE_SQUARED) {
            position = position.add(moved);
        }
        boolean blockedX = !Mth.equal(velocity.x, moved.x);
        boolean blockedZ = !Mth.equal(velocity.z, moved.z);
        boolean blockedY = velocity.y != moved.y;
        boolean onGround = blockedY && velocity.y < 0.0;

        DropEvidence evidence = this.ground.survey(box, drop.size().box(position), position, onGround, moved);
        float friction = onGround ? AIR_DRAG * this.ground.friction() : AIR_DRAG;
        Vec3 slowed = new Vec3((blockedX ? 0.0 : velocity.x) * friction, (blockedY ? 0.0 : velocity.y) * AIR_DRAG,
                (blockedZ ? 0.0 : velocity.z) * friction);

        double fallen = moved.y < 0.0 ? pose.fallDistance() - (float) moved.y : pose.fallDistance();
        boolean landed = onGround && fallen > 0.0;
        DropPose next = new DropPose(position, slowed, onGround, blockedX || blockedZ, onGround ? 0.0 : fallen);
        return new DropState(drop.size(), next, drop.timers().advance(),
                landed ? drop.landings() + 1 : drop.landings(), landed ? fallen : drop.landedFrom(), ticks, evidence,
                slot, false);
    }
}
