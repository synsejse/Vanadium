package com.synsenetwork.vanadium.orb;

import com.synsenetwork.vanadium.drop.DropBlocks;
import com.synsenetwork.vanadium.drop.DropEvidence;
import com.synsenetwork.vanadium.drop.DropGround;
import com.synsenetwork.vanadium.drop.DropMotion;
import com.synsenetwork.vanadium.drop.DropPose;
import com.synsenetwork.vanadium.drop.DropRange;
import com.synsenetwork.vanadium.terrain.MotionResult;
import com.synsenetwork.vanadium.terrain.MotionSolver;
import com.synsenetwork.vanadium.terrain.ShapeDependence;
import com.synsenetwork.vanadium.terrain.TerrainView;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.UUID;

/**
 * Gives an orb on dry ground or in the air one tick, as {@code ExperienceOrb.tick} does on the server: gravity, the
 * player that attracts it, collisions, friction, its bounce and its age. It reads the blocks as an item's turn does.
 * Changes nothing but its own buffers: one per worker.
 */
final class OrbMotion {
    /** In blocks per tick. */
    private static final double GRAVITY = 0.03;

    /** What the air leaves of an orb's speed, per tick. */
    private static final float AIR_DRAG = 0.98F;

    /** What the ground gives back of the speed with which an orb comes down. */
    private static final double BOUNCE = 0.4;

    /** By how much a player in the same place would speed an orb up, in blocks per tick. */
    private static final double PULL = 0.1;

    /** Vanilla doesn't move an entity by less than this, in square blocks. */
    private static final double MIN_MOVE_SQUARED = 1.0E-7;

    private final DropGround ground = new DropGround();
    private final MotionSolver solver = new MotionSolver();

    /**
     * The orb after one turn, {@linkplain OrbState#handBack handed back} if it would come to something that only
     * vanilla can do, or null if it can't have its turn yet: terrain is missing, or the server thread has to let it go
     * further.
     *
     * @param blocks the same for the whole turn, also if the tags are reloaded meanwhile
     * @param slot   the turn's, which is later than the orb's last
     */
    @Nullable OrbState advance(OrbState orb, DropRange range, DropBlocks blocks, TerrainView terrain,
                               OrbTargets targets, long slot) {
        this.ground.begin(blocks, terrain);
        try {
            OrbState next = this.tick(orb, range, terrain, targets, slot);
            if (this.ground.isMissing()) {
                return null;
            }
            return this.ground.isUnsupported() ? orb.handBack() : next;
        } finally {
            this.ground.end();
        }
    }

    private @Nullable OrbState tick(OrbState orb, DropRange range, TerrainView terrain, OrbTargets targets,
                                    long slot) {
        DropPose pose = orb.pose();
        DropEvidence evidence = orb.evidence();
        boolean isKnown = evidence != null && evidence.isCurrent(terrain);
        OrbTarget target = targets.choose(pose.position(), orb.followed());
        if (orb.resting() && isKnown && target == null) {
            return new OrbState(orb.size(), pose, orb.age() + 1, null, true, orb.landings(), orb.landedFrom(),
                    evidence, slot, false);
        }

        AABB box = orb.size().box(pose.position());
        if (!isKnown && this.ground.holdsFast(box)) {
            return orb.handBack();
        }
        Vec3 velocity = pose.velocity().add(0.0, -GRAVITY, 0.0);
        if (target != null) {
            velocity = velocity.add(pull(pose.position(), target.aim()));
        }

        // Written so that NaN is handed back, too.
        if (!(velocity.lengthSqr() <= DropMotion.MAX_SPEED * DropMotion.MAX_SPEED)) {
            return orb.handBack();
        }
        if (!range.covers(box.expandTowards(velocity))) {
            return null;
        }
        MotionResult result = this.solver.solve(terrain, box, velocity, 0.0F, pose.onGround());
        if (result instanceof MotionResult.MissingTerrain) {
            return null;
        }
        if (!(result instanceof MotionResult.Moved moved) || moved.dependence() == ShapeDependence.ANY_ENTITY) {
            return orb.handBack();
        }
        return this.settle(orb, box, velocity, moved.displacement(), target == null ? null : target.player(), slot);
    }

    /** What a player adds to an orb's velocity: more from near. */
    private static Vec3 pull(Vec3 orb, Vec3 aim) {
        Vec3 way = aim.subtract(orb);
        double power = 1.0 - Math.sqrt(way.lengthSqr()) / OrbTargets.REACH;
        return way.normalize().scale(power * power * PULL);
    }

    /**
     * What {@code Entity.move} and the rest of the orb's tick leave behind.
     *
     * @param velocity what the orb wanted to move by
     * @param moved    how far it got
     */
    private OrbState settle(OrbState orb, AABB box, Vec3 velocity, Vec3 moved, @Nullable UUID followed, long slot) {
        DropPose pose = orb.pose();
        double movedSquared = moved.lengthSqr();
        boolean moves = movedSquared > MIN_MOVE_SQUARED || velocity.lengthSqr() - movedSquared < MIN_MOVE_SQUARED;
        Vec3 position = moves ? pose.position().add(moved) : pose.position();
        boolean blockedX = !Mth.equal(velocity.x, moved.x);
        boolean blockedZ = !Mth.equal(velocity.z, moved.z);
        boolean blockedY = velocity.y != moved.y;
        boolean onGround = blockedY && velocity.y < 0.0;

        DropEvidence evidence = this.ground.survey(box, orb.size().box(position), position, onGround, moved);
        float friction = onGround ? AIR_DRAG * this.ground.friction() : AIR_DRAG;
        boolean bounces = onGround && velocity.y < -GRAVITY;
        // What is left of its speed would never move it again, and only make each turn look at all blocks.
        boolean resting = onGround && !moves && !bounces && followed == null;
        Vec3 slowed = Vec3.ZERO;
        if (!resting) {
            double speedY = bounces ? -velocity.y * BOUNCE : (blockedY ? 0.0 : velocity.y) * friction;
            slowed = new Vec3((blockedX ? 0.0 : velocity.x) * friction, speedY,
                    (blockedZ ? 0.0 : velocity.z) * friction);
        }

        double fallen = moved.y < 0.0 ? pose.fallDistance() - (float) moved.y : pose.fallDistance();
        boolean landed = onGround && fallen > 0.0;
        DropPose next = new DropPose(position, slowed, onGround, blockedX || blockedZ, onGround ? 0.0 : fallen);
        return new OrbState(orb.size(), next, orb.age() + 1, followed, resting,
                landed ? orb.landings() + 1 : orb.landings(), landed ? fallen : orb.landedFrom(), evidence, slot,
                false);
    }
}
