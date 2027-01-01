package com.synsenetwork.vanadium.mixin.world.entity.vehicle.boat;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.vehicle.BoatAccess;
import com.synsenetwork.vanadium.vehicle.SeatedRiders;
import com.synsenetwork.vanadium.vehicle.VehicleTurns;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityDimensions;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.vehicle.VehicleEntity;
import net.minecraft.world.entity.vehicle.boat.AbstractBoat;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/**
 * Vanilla keeps what carries a boat to itself, and finds its riders' seats on the server thread. Here a turn may have
 * found both.
 */
@Mixin(AbstractBoat.class)
public abstract class AbstractBoatMixin extends VehicleEntity implements BoatAccess {
    @Shadow
    private AbstractBoat.Status status;

    @Shadow
    private double lastYd;

    @Shadow
    private float outOfControlTicks;

    @Unique
    private @Nullable VehicleTurns vanadium$turns;

    @Unique
    private @Nullable SeatedRiders vanadium$seated;

    protected AbstractBoatMixin(EntityType<?> type, Level level) {
        super(type, level);
    }

    @Shadow
    private int getBubbleTime() {
        throw new AssertionError();
    }

    @Shadow
    protected abstract int getMaxPassengers();

    @Shadow
    protected abstract float getSinglePassengerXOffset();

    @Shadow
    protected abstract double rideHeight(EntityDimensions dimensions);

    @Override
    public AbstractBoat.@Nullable Status vanadium$status() {
        return this.status;
    }

    @Override
    public double vanadium$lastVerticalSpeed() {
        return this.lastYd;
    }

    @Override
    public void vanadium$setCarried(AbstractBoat.Status status, double lastVerticalSpeed) {
        this.status = status;
        this.lastYd = lastVerticalSpeed;
    }

    @Override
    public float vanadium$outOfControlTicks() {
        return this.outOfControlTicks;
    }

    @Override
    public int vanadium$bubbleTime() {
        return this.getBubbleTime();
    }

    @Override
    public int vanadium$maxRiders() {
        return this.getMaxPassengers();
    }

    @Override
    public float vanadium$singleRiderOffset() {
        return this.getSinglePassengerXOffset();
    }

    @Override
    public double vanadium$rideHeight() {
        AbstractBoat boat = (AbstractBoat) (Object) this;
        return this.rideHeight(boat.getDimensions(boat.getPose()));
    }

    @Override
    public AABB vanadium$boxAt(Vec3 position) {
        return this.makeBoundingBox(position);
    }

    @Override
    public @Nullable VehicleTurns vanadium$turns() {
        return this.vanadium$turns;
    }

    @Override
    public void vanadium$setTurns(@Nullable VehicleTurns turns) {
        this.vanadium$turns = turns;
    }

    @Override
    public void vanadium$setSeated(@Nullable SeatedRiders seated) {
        this.vanadium$seated = seated;
    }

    @WrapMethod(method = "positionRider")
    private void vanadium$takeSeat(Entity passenger, Entity.MoveFunction moveFunction, Operation<Void> original) {
        SeatedRiders seated = this.vanadium$seated;
        if (seated == null || !seated.place((AbstractBoat) (Object) this, passenger, moveFunction)) {
            original.call(passenger, moveFunction);
        }
    }
}
