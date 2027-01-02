package com.synsenetwork.vanadium.mob;

import com.synsenetwork.vanadium.terrain.MotionResult;
import com.synsenetwork.vanadium.terrain.MotionSolver;
import com.synsenetwork.vanadium.terrain.ShapeDependence;
import com.synsenetwork.vanadium.terrain.TerrainBlock;
import com.synsenetwork.vanadium.terrain.TerrainView;
import it.unimi.dsi.fastutil.HashCommon;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import static com.synsenetwork.vanadium.mob.GroundTable.TOUCH_TOLERANCE;

/**
 * Works out a body's next turn from nothing but its state, what the server thread told it and the terrain: where it
 * strolls, hunts and looks, when it eats or lays an egg, and vanilla's {@code LivingEntity.aiStep} and
 * {@code travelInAir} for a mob on dry ground. The same input always gives the same turn.
 *
 * <p>Keeps buffers between calls: one per worker, used by one thread at a time.
 */
final class MobMotion {
    /** One in so many turns begins a stroll, as in vanilla's {@code RandomStrollGoal}. */
    private static final int STROLL_INTERVAL = 120;
    /** How far away a stroll ends at most, along each axis, in blocks. */
    private static final int STROLL_DISTANCE = 10;

    /** One in so many turns begins a grown sheep's meal, if there is something to eat. */
    private static final int MEAL_INTERVAL = 1000;
    /** A chicken lays its next egg after so many turns, and up to as many again. */
    private static final int MIN_EGG_TURNS = 6000;

    /** Vanilla's probability of looking at a player or elsewhere, per turn. */
    private static final float LOOK_PROBABILITY = 0.02F;
    private static final float HEAD_TURN_DEGREES = 10.0F;
    /** The same for a body that hunts. */
    private static final float HUNTING_TURN_DEGREES = 30.0F;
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

    /** SplitMix64's, which reaches every state. */
    private static final long RANDOM_STEP = 0x9E3779B97F4A7C15L;

    private final GroundTable ground;
    private final MobNavigation navigation;
    private final MobPursuit pursuit;
    private final BowPursuit bowPursuit;
    private final MotionSolver solver = new MotionSolver();

    /** The body's random state during a call. */
    private long random;

    MobMotion(GroundTable ground) {
        this.ground = ground;
        this.navigation = new MobNavigation(ground);
        this.pursuit = new MobPursuit(this.navigation);
        this.bowPursuit = new BowPursuit(this.navigation, this.pursuit);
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
        MobIntent intent = this.chooseWalk(this.doChores(body, terrain, slot), body, input, terrain, slot);
        if (intent == null) {
            return body.handBack();
        }
        intent = this.chooseLook(intent, input);

        float yRot = pose.yRot();
        Vec3 heading = this.navigation.heading();
        // Where it stands, a hunter turns to its prey.
        Vec3 faced = heading == null && input.prey() != null ? input.prey().position() : heading;
        if (faced != null) {
            yRot = Mth.wrapDegrees(Mth.approachDegrees(yRot,
                    yRotTowards(faced.x - pose.position().x, faced.z - pose.position().z), MAX_TURN_DEGREES));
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
        if (heading != null) {
            if (pose.onGround() && pose.blocked() && this.navigation.isClimbing()) {
                velocity = new Vec3(velocity.x, Math.max(traits.jumpPower(), velocity.y), velocity.z);
            }
            float speed = input.prey() == null ? traits.strollSpeed() : traits.movementSpeed();
            velocity = velocity.add(walkingAcceleration(speed, friction, pose.onGround(), yRot));
        } else if (input.prey() != null && intent.hunt().aim() != null && pose.onGround()) {
            float speed = traits.movementSpeed() * BowPursuit.STRAFE_SPEED;
            velocity = velocity.add(this.bowPursuit.strafe(intent.hunt().aim(), body, input, yRot, terrain)
                    .scale(groundInfluence(speed, friction)));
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

        GroundTable.Support support = this.ground.support(terrain, traits.box(position), onGround);
        if (support == GroundTable.Support.MISSING) {
            return null;
        }
        if (support == GroundTable.Support.UNSUPPORTED) {
            return body.handBack();
        }

        float airDrag = modifiedFriction(AIR_DRAG, traits.airDragModifier());
        double slowedY = ((stoppedY ? 0.0 : velocity.y) - traits.gravity())
                * modifiedFriction(FALL_DRAG, traits.airDragModifier());
        if (!onGround && slowedY < 0.0) {
            slowedY *= traits.descent();
        }
        Vec3 slowed = new Vec3((stoppedX ? 0.0 : velocity.x) * friction * airDrag, slowedY,
                (stoppedZ ? 0.0 : velocity.z) * friction * airDrag);

        boolean landed = onGround && fallDistance > 0.0;
        MobPose next = turnHead(new MobPose(position, slowed, yRot, pose.xRot(), pose.headYRot(), onGround,
                stoppedX || stoppedZ, onGround ? 0.0 : fallDistance), traits, intent, input);
        return new MobBody(traits, next, intent.withRandom(this.random), input.impulse(),
                landed ? body.landings() + 1 : body.landings(), landed ? fallDistance : body.landedFrom(), slot, false);
    }

    /** What the body means to do in this turn, once its eggs and meals are seen to. */
    private MobIntent doChores(MobBody body, TerrainView terrain, long slot) {
        MobIntent intent = body.intent();
        MobChores chores = intent.chores();
        if (slot >= chores.eggSlot()) {
            chores = chores.layEgg(slot + MIN_EGG_TURNS + this.nextInt(MIN_EGG_TURNS));
        }
        Pasture pasture = body.traits().pasture();
        if (pasture != null) {
            chores = this.graze(chores, pasture, body.pose().position(), terrain, slot);
        }
        return chores == intent.chores() ? intent : intent.withChores(chores);
    }

    /** Begins a meal now and then, and goes on with one until it ends, as {@code EatBlockGoal} does. */
    private MobChores graze(MobChores chores, Pasture pasture, Vec3 position, TerrainView terrain, long slot) {
        if (!chores.isEating()) {
            return this.nextInt(MEAL_INTERVAL) == 0 && isFed(pasture, position, terrain) ? chores.beginMeal(slot)
                    : chores;
        }

        if (slot >= chores.biteSlot()) {
            chores = isFed(pasture, position, terrain)
                    ? chores.bite(BlockPos.asLong(Mth.floor(position.x), Mth.floor(position.y), Mth.floor(position.z)))
                    : chores.missBite();
        }
        return slot >= chores.mealEnd() ? chores.endMeal() : chores;
    }

    /** Whether there is something to eat here. Without its terrain the body doesn't get through this turn anyway. */
    private static boolean isFed(Pasture pasture, Vec3 position, TerrainView terrain) {
        int x = Mth.floor(position.x);
        int y = Mth.floor(position.y);
        int z = Mth.floor(position.z);
        TerrainBlock feet = GroundTable.block(terrain, x, y, z);
        TerrainBlock below = GroundTable.block(terrain, x, y - 1, z);
        return feet != null && below != null && pasture.feeds(feet.stateId(), below.stateId());
    }

    /**
     * Hunts the prey if there is one. Otherwise begins a stroll now and then, and goes on with one until it ends or a
     * meal begins. Null if only vanilla may find a way to the prey.
     */
    private @Nullable MobIntent chooseWalk(MobIntent intent, MobBody body, HostInput input, TerrainView terrain,
                                           long slot) {
        this.navigation.clear();
        if (intent.chores().isEating()) {
            return intent.stand();
        }
        if (input.prey() != null) {
            if (intent.hunt().aim() != null) {
                return this.bowPursuit.advance(intent, body, input, input.prey(), terrain, slot, this.nextLong());
            }
            return this.pursuit.advance(intent, body, input, input.prey(), terrain, slot);
        }
        if (intent.hunt().isHunting()) {
            return intent.stand().withHunt(intent.hunt().end());
        }

        MobPose pose = body.pose();
        if (intent.isWalking()) {
            intent = intent.withTurns(intent.walkTurns() - 1, pose.blocked() ? intent.blockedTurns() + 1 : 0);
            if (!intent.isWalking()) {
                return intent.stand();
            }
        } else {
            if (!pose.onGround() || input.idle() || this.nextInt(STROLL_INTERVAL) != 0) {
                return intent;
            }

            // Well inside the range, so that the body also stops in it.
            double reach = HostInput.RANGE - 1.0;
            double targetX = Math.clamp(pose.position().x + this.nextInt(2 * STROLL_DISTANCE + 1) - STROLL_DISTANCE,
                    input.centerX() - reach, input.centerX() + reach);
            double targetZ = Math.clamp(pose.position().z + this.nextInt(2 * STROLL_DISTANCE + 1) - STROLL_DISTANCE,
                    input.centerZ() - reach, input.centerZ() + reach);
            intent = intent.walkTo(targetX, targetZ, MobNavigation.MAX_WALK_TURNS);
        }
        return this.navigation.advance(intent, body, input, terrain);
    }

    /** Looks at a player or elsewhere now and then, as {@code LookAtPlayerGoal} and {@code RandomLookAroundGoal} do. */
    private MobIntent chooseLook(MobIntent intent, HostInput input) {
        if (input.prey() != null) {
            return intent.withLook(0, false, intent.lookYRot());
        }
        int lookTurns = Math.max(0, intent.lookTurns() - 1);
        boolean watching = intent.watching();
        float lookYRot = intent.lookYRot();
        if (intent.isWalking() || intent.chores().isEating() || watching && input.watched() == null) {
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
        return intent.withLook(lookTurns, watching, lookYRot);
    }

    private static MobPose turnHead(MobPose pose, MobTraits traits, MobIntent intent, HostInput input) {
        float wantedY = pose.yRot();
        float wantedX = 0.0F;
        Prey prey = input.prey();
        Vec3 watched = prey == null ? input.watched() : prey.eyes();
        boolean looking = prey != null || intent.lookTurns() > 0;
        if (looking && prey == null && !intent.watching()) {
            wantedY = intent.lookYRot();
        } else if (looking && watched != null) {
            double distanceX = watched.x - pose.position().x;
            double distanceY = watched.y - pose.position().y - traits.eyeHeight();
            double distanceZ = watched.z - pose.position().z;
            wantedY = yRotTowards(distanceX, distanceZ);
            wantedX = Mth.clamp((float) -Math.toDegrees(Mth.atan2(distanceY, Math.hypot(distanceX, distanceZ))),
                    -MAX_PITCH_DEGREES, MAX_PITCH_DEGREES);
        }

        float headYRot = Mth.approachDegrees(pose.headYRot(), wantedY,
                prey == null ? HEAD_TURN_DEGREES : HUNTING_TURN_DEGREES);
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
                TerrainBlock block = GroundTable.block(terrain, x, supportY, z);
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
        return GroundTable.block(terrain, nearestX, Mth.floor(position.y - FRICTION_DEPTH), nearestZ);
    }

    private static Vec3 walkingAcceleration(float speed, float friction, boolean onGround, float yRot) {
        float influence = onGround ? groundInfluence(speed, friction) : AIR_ACCELERATION;
        double forward = (double) Math.min(speed, 1.0F) * influence;
        return new Vec3(-Mth.sin(yRot * DEGREES_TO_RADIANS) * forward, 0.0,
                Mth.cos(yRot * DEGREES_TO_RADIANS) * forward);
    }

    /** How much of its input a body on the ground turns into velocity, in blocks per turn. */
    private static float groundInfluence(float speed, float friction) {
        return friction > ORDINARY_FRICTION ? speed * (GROUND_ACCELERATION / (friction * friction * friction)) : speed;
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
