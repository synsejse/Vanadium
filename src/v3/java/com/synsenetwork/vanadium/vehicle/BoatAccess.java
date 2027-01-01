package com.synsenetwork.vanadium.vehicle;

import net.minecraft.world.entity.vehicle.boat.AbstractBoat;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

/** What {@link VehicleTurns} needs of a vanilla boat. Server thread. */
public interface BoatAccess {
    /** What carried the boat in its last tick, or null before the first. */
    AbstractBoat.@Nullable Status vanadium$status();

    /** Its speed upwards before its last collision, in blocks per tick. */
    double vanadium$lastVerticalSpeed();

    /** Goes on from what a turn has found. */
    void vanadium$setCarried(AbstractBoat.Status status, double lastVerticalSpeed);

    /** For how many ticks it has been under water. */
    float vanadium$outOfControlTicks();

    /** For how many ticks a bubble column goes on shaking it, or 0. */
    int vanadium$bubbleTime();

    int vanadium$maxRiders();

    /** How far in front of its middle a rider sits alone, in blocks. */
    float vanadium$singleRiderOffset();

    /** How far above its underside riders are attached, in blocks. */
    double vanadium$rideHeight();

    /** The box that the boat would have at this position. */
    AABB vanadium$boxAt(Vec3 position);

    /** Those that move the boat in place of vanilla, or null. */
    @Nullable VehicleTurns vanadium$turns();

    void vanadium$setTurns(@Nullable VehicleTurns turns);

    /** Where its turn has put the riders, while they have their ticks. Null otherwise. */
    void vanadium$setSeated(@Nullable SeatedRiders seated);
}
