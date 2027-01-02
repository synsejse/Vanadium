package com.synsenetwork.vanadium.mob;

import com.synsenetwork.vanadium.terrain.TerrainView;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

/**
 * Takes a hostile body to its {@link Prey}, in place of the walking in vanilla's {@code MeleeAttackGoal}. In a straight
 * line it follows every step of the prey. On a way around something it looks for another one now and then, and stays on
 * the old one unless a single slice of a search finds it. The {@link MobNavigation} does both.
 *
 * <p>One per worker, used by one thread at a time.
 */
final class MobPursuit {
    /**
     * How far beside the body its prey may be for a turn to ask for a hit, in blocks. Vanilla's range is 0.83. The rest
     * is for a sight that is a little old, because the server thread measures again.
     */
    static final double STRIKE_REACH = 1.25;

    /** As near as this the body has got to its prey, in blocks sideways. */
    private static final double ARRIVAL_DISTANCE = 0.5;

    /** How far from the middle of the body's range it goes, along x and z, so that it also stops in it. */
    private static final double RANGE = HostInput.RANGE - 1.0;

    /** Vanilla takes 4 to 10 ticks between two paths. */
    private static final int TURNS_BETWEEN_ROUTES = 10;
    /** How far the end of the walk may be from the prey before the body looks for another way, in blocks. */
    private static final double MAX_DEVIATION = 1.0;

    private final MobNavigation navigation;

    MobPursuit(MobNavigation navigation) {
        this.navigation = navigation;
    }

    /**
     * Goes on with the hunt for one turn, after {@link MobNavigation#clear}. Null if the body can't get to the prey in
     * the ways that its turns know. Vanilla knows more, such as drops, water and doors.
     */
    @Nullable MobIntent advance(MobIntent intent, MobBody body, HostInput input, Prey prey, TerrainView terrain,
                                long slot) {
        MobPose pose = body.pose();
        Vec3 position = pose.position();
        boolean reaches = prey.isWithin(body.traits().box(position), STRIKE_REACH);
        if (intent.hunt().prey() != prey.entity()) {
            // Where it was going has nothing to do with this one.
            intent = intent.stand().withHunt(intent.hunt().on(prey.entity(), reaches, slot));
        }
        intent = intent.withHunt(intent.hunt().withReach(reaches));

        double distanceX = prey.position().x - position.x;
        double distanceZ = prey.position().z - position.z;
        double part = Math.min(partInRange(position.x, distanceX, input.centerX()),
                partInRange(position.z, distanceZ, input.centerZ()));
        double targetX = position.x + distanceX * part;
        double targetZ = position.z + distanceZ * part;
        boolean isNear = Math.hypot(distanceX, distanceZ) * part < ARRIVAL_DISTANCE;
        if (isNear && (reaches || intent.route() == null)) {
            // Right below or above the prey. At the end of the range it only waits for the server thread.
            boolean isOnAnotherFloor = part == 1.0 && !reaches && pose.onGround();
            return isOnAnotherFloor ? null : intent.stand();
        }

        if (intent.isWalking()) {
            intent = intent.withTurns(intent.walkTurns() - 1, pose.blocked() ? intent.blockedTurns() + 1 : 0);
        }
        if (!intent.isWalking()) {
            intent = intent.walkTo(targetX, targetZ, MobNavigation.MAX_WALK_TURNS);
        } else if (intent.route() == null) {
            intent = intent.withTarget(targetX, targetZ);
        } else if (intent.route() instanceof MobRoute.Path && pose.onGround() && slot >= intent.hunt().nextRoute()
                && Mth.square(targetX - intent.targetX()) + Mth.square(targetZ - intent.targetZ())
                > MAX_DEVIATION * MAX_DEVIATION) {
            intent = this.navigation.redirect(
                    intent.withHunt(intent.hunt().withNextRoute(slot + TURNS_BETWEEN_ROUTES)), targetX, targetZ, body,
                    input, terrain);
        }

        MobIntent next = this.navigation.advance(intent, body, input, terrain);
        return this.navigation.hasGivenUp() && !reaches ? null : next;
    }

    /** How much of the distance along one axis the body can go before the end of its range, from 0 to 1. */
    private static double partInRange(double position, double distance, double center) {
        if (distance == 0.0) {
            return 1.0;
        }
        double end = distance > 0.0 ? center + RANGE : center - RANGE;
        return Math.clamp((end - position) / distance, 0.0, 1.0);
    }
}
