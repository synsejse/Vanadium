package com.synsenetwork.vanadium.vehicle;

import net.minecraft.tags.EntityTypeTags;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.entity.vehicle.boat.AbstractBoat;
import net.minecraft.world.entity.vehicle.boat.Boat;
import net.minecraft.world.entity.vehicle.boat.ChestBoat;
import net.minecraft.world.entity.vehicle.boat.ChestRaft;
import net.minecraft.world.entity.vehicle.boat.Raft;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * Which boats can have turns of their own, and when: boats and rafts, also with chests, in which nobody but mobs sit.
 * Everything else, such as boats that players steer, empty ones, leashes, fire, bubble columns and sinking, is
 * vanilla's. Server thread.
 */
final class OrdinaryBoats {
    /** How far from the world border, in blocks: more than a boat gets before the server thread looks again. */
    private static final double BORDER_DISTANCE = 16.0;

    /** By how much riders that sit across turn from the boat's heading, in degrees. Vanilla goes by the entity id. */
    private static final float EVEN_SIDE_YAW = 90.0F;
    private static final float ODD_SIDE_YAW = 270.0F;

    private OrdinaryBoats() {
    }

    /** The entity if it is of a type that can have turns, else null. A mod's subclass may do something else. */
    static @Nullable AbstractBoat ofPortedType(Entity entity) {
        Class<?> type = entity.getClass();
        boolean ported = type == Boat.class || type == Raft.class || type == ChestBoat.class
                || type == ChestRaft.class;
        return ported ? (AbstractBoat) entity : null;
    }

    /** Whether the boat is in a state that its turns know. Its riders are {@link #ridersOf}'s matter. */
    static boolean isSuitable(WorldBorder border, AbstractBoat boat) {
        if (!boat.isVehicle() || boat.isPassenger() || boat.isRemoved() || boat.isLeashed() || boat.noPhysics
                || boat.isNoGravity()) {
            return false;
        }

        BoatAccess access = (BoatAccess) boat;
        AbstractBoat.Status status = access.vanadium$status();
        boolean afloat = status != null && status != AbstractBoat.Status.UNDER_WATER
                && status != AbstractBoat.Status.UNDER_FLOWING_WATER && access.vanadium$outOfControlTicks() == 0.0F
                && access.vanadium$bubbleTime() == 0;
        boolean unharmed = boat.getRemainingFireTicks() <= 0 && !boat.isInPowderSnow && !boat.wasInPowderSnow;
        return afloat && unharmed && border.getDistanceToBorder(boat) > BORDER_DISTANCE;
    }

    /** What the seats depend on, in their order, or null if the turns can't seat one of the riders. */
    static @Nullable List<Rider> ridersOf(AbstractBoat boat) {
        List<Entity> passengers = boat.getPassengers();
        if (passengers.size() > ((BoatAccess) boat).vanadium$maxRiders()) {
            return null;
        }

        List<Rider> riders = new ArrayList<>(passengers.size());
        for (Entity passenger : passengers) {
            if (!(passenger instanceof Mob) || !passenger.isAlive() || passenger.isVehicle()) {
                return null;
            }
            Vec3 attachment = passenger.getVehicleAttachmentPoint(boat);
            if (attachment.x != 0.0 || attachment.z != 0.0) {
                // It would turn with the rider.
                return null;
            }
            riders.add(new Rider(passenger.getUUID(), passenger instanceof Animal,
                    passenger.is(EntityTypeTags.CAN_TURN_IN_BOATS),
                    passenger.getId() % 2 == 0 ? EVEN_SIDE_YAW : ODD_SIDE_YAW, attachment.y));
        }
        return List.copyOf(riders);
    }

    static BoatTraits traitsOf(AbstractBoat boat) {
        BoatAccess access = (BoatAccess) boat;
        return new BoatTraits(boat.getBbWidth(), boat.getBbHeight(), access.vanadium$rideHeight(),
                access.vanadium$singleRiderOffset(), access.vanadium$maxRiders());
    }

    /** The boat as the last tick or somebody else has left it. */
    static BoatPose poseOf(AbstractBoat boat) {
        BoatAccess access = (BoatAccess) boat;
        AbstractBoat.Status status = access.vanadium$status();
        if (status == null) {
            throw new IllegalStateException(boat + " has had no tick yet");
        }
        return new BoatPose(boat.position(), boat.getDeltaMovement(), boat.getYRot(), boat.getXRot(), boat.onGround(),
                boat.horizontalCollision, boat.fallDistance, status, access.vanadium$lastVerticalSpeed());
    }
}
