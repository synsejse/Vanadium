package com.synsenetwork.vanadium.mob;

import com.synsenetwork.vanadium.terrain.TerrainView;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.Objects;

/**
 * Hunts with a bow, in place of vanilla's {@code RangedBowAttackGoal}: the body comes near with the {@link MobPursuit},
 * strafes around prey that it has seen for a while, and draws and shoots meanwhile ({@link BowAim}).
 *
 * <p>One per worker, used by one thread at a time.
 */
final class BowPursuit {
    /** Of vanilla's strafing, as part of the body's speed. */
    static final float STRAFE_SPEED = 0.25F;

    /** As near as this to its prey the body strafes, in blocks. */
    private static final double RADIUS = 15.0;

    /** Parts of the squared radius within which it backs away, and beyond which it doesn't. */
    private static final double NEAR_PART = 0.25;
    private static final double FAR_PART = 0.75;

    /** So long the body has to see its prey before it strafes, and then keeps each direction, in turns. */
    private static final int STEADY_TURNS = 20;
    private static final int STRAFE_TURNS = 20;
    private static final float TURN_PROBABILITY = 0.3F;

    /** Forwards and sideways, as vanilla's goal asks for. */
    private static final double STRAFE_INPUT = 0.5;

    /** A body that sees its prey but finds no way to it tries again after so many turns. */
    private static final int TURNS_BETWEEN_APPROACHES = 20;

    private static final float DEGREES_TO_RADIANS = (float) (Math.PI / 180.0);

    private final MobNavigation navigation;
    private final MobPursuit pursuit;

    BowPursuit(MobNavigation navigation, MobPursuit pursuit) {
        this.navigation = navigation;
        this.pursuit = pursuit;
    }

    /**
     * Goes on with the hunt for one turn, after {@link MobNavigation#clear}. Null if the body neither sees the prey nor
     * can get to it in the ways that its turns know.
     *
     * @param random bits for what this turn leaves to chance
     */
    @Nullable MobIntent advance(MobIntent intent, MobBody body, HostInput input, Prey prey, TerrainView terrain,
                                long slot, long random) {
        if (intent.hunt().prey() != prey.entity()) {
            intent = intent.stand().withHunt(intent.hunt().on(prey.entity(), false, slot));
        }

        BowAim aim = Objects.requireNonNull(intent.hunt().aim(), "a body without a bow").look(prey.visible());
        double distanceSquared = body.pose().position().distanceToSqr(prey.position());
        if (distanceSquared <= RADIUS * RADIUS && aim.sightTurns() >= STEADY_TURNS) {
            aim = circle(aim, distanceSquared, random).draw(slot);
            return (intent.isWalking() ? intent.stand() : intent).withHunt(intent.hunt().withAim(aim));
        }

        aim = aim.strafe(BowAim.APPROACHING, aim.clockwise(), aim.backwards()).draw(slot);
        intent = intent.withHunt(intent.hunt().withAim(aim));
        if (prey.visible() && !intent.isWalking() && slot < intent.hunt().nextRoute()) {
            return intent;
        }
        MobIntent next = this.pursuit.advance(intent, body, input, prey, terrain, slot);
        if (next != null || !prey.visible()) {
            return next;
        }
        // Such as on a ledge, where arrows still get to it.
        return intent.stand().withHunt(intent.hunt().withNextRoute(slot + TURNS_BETWEEN_APPROACHES));
    }

    private static BowAim circle(BowAim aim, double distanceSquared, long random) {
        int turns = aim.strafeTurns() + 1;
        boolean clockwise = aim.clockwise();
        boolean backwards = aim.backwards();
        if (turns >= STRAFE_TURNS) {
            clockwise ^= (random >>> 40) * 0x1.0p-24F < TURN_PROBABILITY;
            backwards ^= (random & 0xFFFFFF) * 0x1.0p-24F < TURN_PROBABILITY;
            turns = 0;
        }

        if (distanceSquared > RADIUS * RADIUS * FAR_PART) {
            backwards = false;
        } else if (distanceSquared < RADIUS * RADIUS * NEAR_PART) {
            backwards = true;
        }
        return aim.strafe(turns, clockwise, backwards);
    }

    /**
     * Where a body on the ground strafes, as what vanilla calls the input, turned to the world's axes. As in vanilla it
     * goes forwards if it can't go where it wants to. It stands if that isn't safe either.
     *
     * @param yRot the body's in this turn, in degrees
     */
    Vec3 strafe(BowAim aim, MobBody body, HostInput input, float yRot, TerrainView terrain) {
        if (!aim.isStrafing()) {
            return Vec3.ZERO;
        }

        Vec3 direction = turned(aim.clockwise() ? STRAFE_INPUT : -STRAFE_INPUT,
                aim.backwards() ? -STRAFE_INPUT : STRAFE_INPUT, yRot);
        if (this.isSafe(body, input, direction, terrain)) {
            return direction;
        }
        Vec3 forwards = turned(0.0, 1.0, yRot);
        return this.isSafe(body, input, forwards, terrain) ? forwards : Vec3.ZERO;
    }

    private boolean isSafe(MobBody body, HostInput input, Vec3 direction, TerrainView terrain) {
        return input.isInRange(body.pose().position().add(direction))
                && this.navigation.isSafe(body, direction, terrain);
    }

    private static Vec3 turned(double left, double forwards, float yRot) {
        double sin = Mth.sin(yRot * DEGREES_TO_RADIANS);
        double cos = Mth.cos(yRot * DEGREES_TO_RADIANS);
        return new Vec3(left * cos - forwards * sin, 0.0, forwards * cos + left * sin);
    }
}
