package com.synsenetwork.vanadium.mob;

import com.synsenetwork.vanadium.terrain.MotionResult;
import com.synsenetwork.vanadium.terrain.MotionSolver;
import com.synsenetwork.vanadium.terrain.ShapeDependence;
import com.synsenetwork.vanadium.terrain.TerrainBlock;
import com.synsenetwork.vanadium.terrain.TerrainSection;
import com.synsenetwork.vanadium.terrain.TerrainView;
import it.unimi.dsi.fastutil.HashCommon;
import net.minecraft.core.SectionPos;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

/**
 * Works out a body's next turn from nothing but its state, what the server thread told it and the terrain: where it
 * strolls and looks, and vanilla's {@code LivingEntity.aiStep} and {@code travelInAir} for a mob on dry ground. The
 * same input always gives the same turn.
 *
 * <p>Keeps buffers between calls: one per worker, used by one thread at a time.
 */
final class MobMotion {
    /** One in so many turns begins a stroll, as in vanilla's {@code RandomStrollGoal}. */
    private static final int STROLL_INTERVAL = 120;
    /** How far away a stroll ends at most, along each axis, in blocks. */
    private static final int STROLL_DISTANCE = 10;
    /** A stroll that takes longer ends where the body is. */
    private static final int MAX_STROLL_TURNS = 200;
    /** The same for one that something blocks. Long enough for a jump onto a block. */
    private static final int MAX_BLOCKED_TURNS = 30;
    private static final double ARRIVAL_DISTANCE_SQUARED = 0.25;
    /** How far before itself a walking body looks for ground, in blocks. */
    private static final double LOOK_AHEAD = 0.5;
    /** How far a walking body steps down at most, in blocks. */
    private static final int MAX_STEP_DOWN = 1;

    /** Vanilla's probability of looking at a player or elsewhere, per turn. */
    private static final float LOOK_PROBABILITY = 0.02F;
    private static final float HEAD_TURN_DEGREES = 10.0F;
    private static final float MAX_HEAD_DEGREES = 75.0F;
    private static final float MAX_PITCH_DEGREES = 40.0F;
    /** How far a walking body turns per turn, in degrees. */
    private static final float MAX_TURN_DEGREES = 90.0F;

    /**
     * How far a body falls in its own turns, in blocks: a step down and a jump. Beyond that vanilla settles the
     * landing, which can hurt.
     */
    private static final double MAX_FALL = 1.5;

    /** Vanilla drops slower motion, in blocks per turn. */
    private static final double MIN_SPEED = 0.003;
    private static final float AIR_DRAG = 0.91F;
    private static final float FALL_DRAG = 0.98F;
    private static final float AIR_ACCELERATION = 0.02F;
    /** Vanilla's 0.6³, which cancels the friction of ordinary ground. */
    private static final float GROUND_ACCELERATION = 0.21600002F;
    private static final float ORDINARY_FRICTION = 0.6F;
    private static final float DEGREES_TO_RADIANS = (float) (Math.PI / 180.0);

    /** How deep vanilla looks for the block whose friction counts, in blocks. */
    private static final float FRICTION_DEPTH = 0.500001F;
    /** Overlaps with blocks up to this size don't count as touching them. */
    private static final double TOUCH_TOLERANCE = 1.0E-5;

    /** SplitMix64's, which reaches every state. */
    private static final long RANDOM_STEP = 0x9E3779B97F4A7C15L;

    /** What a box touches. */
    private enum Touched {
        SUPPORTED,
        UNSUPPORTED,
        /** Some of it is missing terrain. */
        MISSING
    }

    private final GroundTable ground;
    private final MotionSolver solver = new MotionSolver();

    /** The body's random state during a call. */
    private long random;

    MobMotion(GroundTable ground) {
        this.ground = ground;
    }

    /**
     * The body after one turn, {@linkplain MobBody#handedBack handed back} if it would come to something that only
     * vanilla can do, or null if it can't have its turn yet: terrain is missing, or the server thread has to let it go
     * further.
     *
     * @param slot the turn's, which is later than the body's last
     * @param push what the bodies around it add to its velocity in this turn ({@link MobContacts})
     */
    @Nullable MobBody advance(MobBody body, HostInput input, TerrainView terrain, long slot, Vec3 push) {
        MobTraits traits = body.traits();
        MobPose pose = body.pose();
        this.random = body.intent().random();
        MobIntent intent = this.chooseLook(this.chooseWalk(body, input, terrain), input);

        float yRot = pose.yRot();
        if (intent.isWalking()) {
            yRot = Mth.wrapDegrees(Mth.approachDegrees(yRot,
                    yRotTowards(intent.targetX() - pose.position().x, intent.targetZ() - pose.position().z),
                    MAX_TURN_DEGREES));
        }

        float friction = 1.0F;
        if (pose.onGround()) {
            TerrainBlock below = this.supportingBlock(terrain, traits, pose.position());
            if (below == null) {
                return null;
            }
            if (!this.ground.isSupported(below.stateId())) {
                return body.handBack();
            }
            friction = modifiedFriction(this.ground.friction(below.stateId()), traits.frictionModifier());
        }

        Vec3 velocity = withoutSlowMotion(
                pose.velocity().add(input.impulse().subtract(body.impulse())).add(push));
        if (intent.isWalking()) {
            if (pose.onGround() && pose.blocked()) {
                velocity = new Vec3(velocity.x, Math.max(traits.jumpPower(), velocity.y), velocity.z);
            }
            velocity = velocity.add(walkingAcceleration(traits.movementSpeed(), friction, pose.onGround(), yRot));
        }

        MotionResult result = this.solver.solve(terrain, traits.box(pose.position()), velocity, traits.stepHeight(),
                pose.onGround());
        if (result instanceof MotionResult.MissingTerrain) {
            return null;
        }
        if (!(result instanceof MotionResult.Moved moved) || moved.dependence() == ShapeDependence.ANY_ENTITY) {
            return body.handBack();
        }

        Vec3 displacement = moved.displacement();
        Vec3 position = pose.position().add(displacement);
        if (!input.isInRange(position)) {
            return null;
        }
        boolean stoppedX = !Mth.equal(velocity.x, displacement.x);
        boolean stoppedZ = !Mth.equal(velocity.z, displacement.z);
        boolean stoppedY = velocity.y != displacement.y;
        boolean onGround = velocity.y == 0.0 ? pose.onGround() : stoppedY && velocity.y < 0.0;
        double fallDistance = pose.fallDistance() + Math.max(0.0, -displacement.y);
        if (fallDistance > MAX_FALL) {
            return body.handBack();
        }

        Touched touched = this.touched(terrain, traits.box(position), onGround);
        if (touched == Touched.MISSING) {
            return null;
        }
        if (touched == Touched.UNSUPPORTED) {
            return body.handBack();
        }

        float airDrag = modifiedFriction(AIR_DRAG, traits.airDragModifier());
        Vec3 slowed = new Vec3((stoppedX ? 0.0 : velocity.x) * friction * airDrag,
                ((stoppedY ? 0.0 : velocity.y) - traits.gravity())
                        * modifiedFriction(FALL_DRAG, traits.airDragModifier()),
                (stoppedZ ? 0.0 : velocity.z) * friction * airDrag);

        boolean landed = onGround && fallDistance > 0.0;
        MobPose next = turnHead(new MobPose(position, slowed, yRot, pose.xRot(), pose.headYRot(), onGround,
                stoppedX || stoppedZ, onGround ? 0.0 : fallDistance), traits, intent, input);
        return new MobBody(traits, next, this.withRandom(intent), input.impulse(),
                landed ? body.landings() + 1 : body.landings(), landed ? fallDistance : body.landedFrom(), slot, false);
    }

    /** Begins a stroll now and then, and ends it where it can't go on. */
    private MobIntent chooseWalk(MobBody body, HostInput input, TerrainView terrain) {
        MobIntent intent = body.intent();
        MobPose pose = body.pose();
        int walkTurns = intent.walkTurns() - 1;
        double targetX = intent.targetX();
        double targetZ = intent.targetZ();
        int blockedTurns = pose.blocked() ? intent.blockedTurns() + 1 : 0;
        if (!intent.isWalking()) {
            if (!pose.onGround() || input.idle() || this.nextInt(STROLL_INTERVAL) != 0) {
                return intent;
            }

            // Well inside the range, so that the body also stops in it.
            double reach = HostInput.RANGE - 1.0;
            walkTurns = MAX_STROLL_TURNS;
            targetX = Math.clamp(pose.position().x + this.nextInt(2 * STROLL_DISTANCE + 1) - STROLL_DISTANCE,
                    input.centerX() - reach, input.centerX() + reach);
            targetZ = Math.clamp(pose.position().z + this.nextInt(2 * STROLL_DISTANCE + 1) - STROLL_DISTANCE,
                    input.centerZ() - reach, input.centerZ() + reach);
            blockedTurns = 0;
        }

        double distanceX = targetX - pose.position().x;
        double distanceZ = targetZ - pose.position().z;
        boolean arrived = distanceX * distanceX + distanceZ * distanceZ < ARRIVAL_DISTANCE_SQUARED;
        if (arrived || blockedTurns > MAX_BLOCKED_TURNS
                || pose.onGround() && !this.hasGroundAhead(terrain, body, distanceX, distanceZ)) {
            walkTurns = 0;
        }
        return new MobIntent(intent.random(), walkTurns, targetX, targetZ, blockedTurns, intent.lookTurns(),
                intent.watching(), intent.lookYRot());
    }

    /** Whether the next blocks in that direction are safe, and there is ground no further down than a step. */
    private boolean hasGroundAhead(TerrainView terrain, MobBody body, double directionX, double directionZ) {
        Vec3 position = body.pose().position();
        double scale = (body.traits().width() / 2.0 + LOOK_AHEAD) / Math.hypot(directionX, directionZ);
        int blockX = Mth.floor(position.x + directionX * scale);
        int blockZ = Mth.floor(position.z + directionZ * scale);
        int feetY = Mth.floor(position.y + TOUCH_TOLERANCE);
        for (int blockY = feetY + 1; blockY >= feetY - 1 - MAX_STEP_DOWN; blockY--) {
            TerrainBlock block = block(terrain, blockX, blockY, blockZ);
            if (block == null || !this.ground.isSupported(block.stateId())) {
                return false;
            }
            if (blockY <= feetY && !block.shape().isEmpty()) {
                return true;
            }
        }
        return false;
    }

    /** Looks at a player or elsewhere now and then, as {@code LookAtPlayerGoal} and {@code RandomLookAroundGoal} do. */
    private MobIntent chooseLook(MobIntent intent, HostInput input) {
        int lookTurns = Math.max(0, intent.lookTurns() - 1);
        boolean watching = intent.watching();
        float lookYRot = intent.lookYRot();
        if (intent.isWalking() || watching && input.watched() == null) {
            lookTurns = 0;
        } else if (lookTurns == 0) {
            if (input.watched() != null && this.nextFloat() < LOOK_PROBABILITY) {
                watching = true;
                lookTurns = 40 + this.nextInt(40);
            } else if (this.nextFloat() < LOOK_PROBABILITY) {
                watching = false;
                lookTurns = 20 + this.nextInt(20);
                lookYRot = this.nextFloat() * 360.0F - 180.0F;
            }
        }
        return new MobIntent(intent.random(), intent.walkTurns(), intent.targetX(), intent.targetZ(),
                intent.blockedTurns(), lookTurns, watching, lookYRot);
    }

    private static MobPose turnHead(MobPose pose, MobTraits traits, MobIntent intent, HostInput input) {
        float wantedY = pose.yRot();
        float wantedX = 0.0F;
        Vec3 watched = input.watched();
        if (intent.lookTurns() > 0 && !intent.watching()) {
            wantedY = intent.lookYRot();
        } else if (intent.lookTurns() > 0 && watched != null) {
            double distanceX = watched.x - pose.position().x;
            double distanceY = watched.y - pose.position().y - traits.eyeHeight();
            double distanceZ = watched.z - pose.position().z;
            wantedY = yRotTowards(distanceX, distanceZ);
            wantedX = Mth.clamp((float) -Math.toDegrees(Mth.atan2(distanceY, Math.hypot(distanceX, distanceZ))),
                    -MAX_PITCH_DEGREES, MAX_PITCH_DEGREES);
        }

        float headYRot = Mth.approachDegrees(pose.headYRot(), wantedY, HEAD_TURN_DEGREES);
        headYRot = Mth.wrapDegrees(Mth.rotateIfNecessary(headYRot, pose.yRot(), MAX_HEAD_DEGREES));
        return new MobPose(pose.position(), pose.velocity(), pose.yRot(),
                Mth.approachDegrees(pose.xRot(), wantedX, MAX_PITCH_DEGREES), headYRot, pose.onGround(),
                pose.blocked(), pose.fallDistance());
    }

    /**
     * The block that a standing body slides on, as in vanilla: at the nearest block that holds it, half a block below
     * the feet. Null if terrain is missing.
     */
    private @Nullable TerrainBlock supportingBlock(TerrainView terrain, MobTraits traits, Vec3 position) {
        AABB box = traits.box(position);
        int supportY = Mth.floor(position.y - TOUCH_TOLERANCE);
        int nearestX = Mth.floor(position.x);
        int nearestZ = Mth.floor(position.z);
        double nearest = Double.MAX_VALUE;
        for (int x = Mth.floor(box.minX + TOUCH_TOLERANCE); x <= Mth.floor(box.maxX - TOUCH_TOLERANCE); x++) {
            for (int z = Mth.floor(box.minZ + TOUCH_TOLERANCE); z <= Mth.floor(box.maxZ - TOUCH_TOLERANCE); z++) {
                TerrainBlock block = block(terrain, x, supportY, z);
                if (block == null) {
                    return null;
                }

                double distance = Mth.square(x + 0.5 - position.x) + Mth.square(z + 0.5 - position.z);
                if (!block.shape().isEmpty() && distance < nearest) {
                    nearest = distance;
                    nearestX = x;
                    nearestZ = z;
                }
            }
        }
        return block(terrain, nearestX, Mth.floor(position.y - FRICTION_DEPTH), nearestZ);
    }

    /** Whether the table supports all blocks that the box is in and, if it stands, on. */
    private Touched touched(TerrainView terrain, AABB box, boolean onGround) {
        int firstY = Mth.floor(box.minY + TOUCH_TOLERANCE);
        int supportY = onGround ? Mth.floor(box.minY - TOUCH_TOLERANCE) : firstY;
        for (int y = supportY; y <= Mth.floor(box.maxY - TOUCH_TOLERANCE); y++) {
            for (int x = Mth.floor(box.minX + TOUCH_TOLERANCE); x <= Mth.floor(box.maxX - TOUCH_TOLERANCE); x++) {
                for (int z = Mth.floor(box.minZ + TOUCH_TOLERANCE); z <= Mth.floor(box.maxZ - TOUCH_TOLERANCE); z++) {
                    TerrainBlock block = block(terrain, x, y, z);
                    if (block == null) {
                        return Touched.MISSING;
                    }
                    // Beside the block that holds the body there may be water, which it doesn't touch.
                    if ((y >= firstY || !block.shape().isEmpty()) && !this.ground.isSupported(block.stateId())) {
                        return Touched.UNSUPPORTED;
                    }
                }
            }
        }
        return Touched.SUPPORTED;
    }

    private static @Nullable TerrainBlock block(TerrainView terrain, int x, int y, int z) {
        TerrainSection section = terrain.section(SectionPos.blockToSectionCoord(x), SectionPos.blockToSectionCoord(y),
                SectionPos.blockToSectionCoord(z));
        return section == null ? null : section.block(x, y, z);
    }

    private static Vec3 walkingAcceleration(float speed, float friction, boolean onGround, float yRot) {
        float influence = AIR_ACCELERATION;
        if (onGround) {
            influence = friction > ORDINARY_FRICTION
                    ? speed * (GROUND_ACCELERATION / (friction * friction * friction))
                    : speed;
        }
        double forward = (double) Math.min(speed, 1.0F) * influence;
        return new Vec3(-Mth.sin(yRot * DEGREES_TO_RADIANS) * forward, 0.0,
                Mth.cos(yRot * DEGREES_TO_RADIANS) * forward);
    }

    private static Vec3 withoutSlowMotion(Vec3 velocity) {
        return new Vec3(Math.abs(velocity.x) < MIN_SPEED ? 0.0 : velocity.x,
                Math.abs(velocity.y) < MIN_SPEED ? 0.0 : velocity.y,
                Math.abs(velocity.z) < MIN_SPEED ? 0.0 : velocity.z);
    }

    private static float modifiedFriction(float friction, float modifier) {
        return Mth.clamp(1.0F - (1.0F - friction) * modifier, 0.0F, 1.0F);
    }

    private static float yRotTowards(double distanceX, double distanceZ) {
        return (float) Math.toDegrees(Mth.atan2(distanceZ, distanceX)) - 90.0F;
    }

    private MobIntent withRandom(MobIntent intent) {
        return new MobIntent(this.random, intent.walkTurns(), intent.targetX(), intent.targetZ(),
                intent.blockedTurns(), intent.lookTurns(), intent.watching(), intent.lookYRot());
    }

    /** From 0 to {@code bound} - 1. */
    private int nextInt(int bound) {
        return (int) ((this.nextLong() >>> 33) * bound >>> 31);
    }

    /** From 0 to 1, without 1. */
    private float nextFloat() {
        return (this.nextLong() >>> 40) * 0x1.0p-24F;
    }

    private long nextLong() {
        this.random += RANDOM_STEP;
        return HashCommon.murmurHash3(this.random);
    }
}
