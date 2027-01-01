package com.synsenetwork.vanadium.vehicle;

import com.synsenetwork.vanadium.turn.TurnHandle;
import net.minecraft.world.entity.vehicle.boat.AbstractBoat;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.List;

/**
 * A vanilla boat that has turns of its own, and what the server thread has made of them: the vanilla boat follows the
 * published one, and whatever differs from what it was given comes from somebody else. All of it is the server
 * thread's, except {@link #tree}.
 */
final class AdoptedBoat {
    final AbstractBoat boat;
    final VehicleTurn turn;
    final TurnHandle handle;

    /** The latest that is published. */
    VehicleInput input;

    /** What is around the boat in this tick, also if that could not be published yet. */
    List<AABB> obstacles;

    /** All pushes so far, also those that could not be published yet. */
    Vec3 impulse = Vec3.ZERO;

    /** The {@link VehicleTree#lastTurn} of what the vanilla boat was given last. */
    long installedTurn;

    /** The {@code moveDist} at which it makes its next step. */
    float nextStep;

    /** The game time of the vanilla boat's last tick. */
    long lastTick;

    /** What the vanilla boat was given last. */
    private Vec3 position;
    private Vec3 velocity;
    private float yRot;
    private float xRot;

    AdoptedBoat(AbstractBoat boat, VehicleTurn turn, TurnHandle handle, VehicleInput input, long installedTurn) {
        this.boat = boat;
        this.turn = turn;
        this.handle = handle;
        this.input = input;
        this.obstacles = input.obstacles();
        this.installedTurn = installedTurn;
        this.nextStep = (int) boat.moveDist + 1;
        this.position = boat.position();
        this.velocity = boat.getDeltaMovement();
        this.yRot = boat.getYRot();
        this.xRot = boat.getXRot();
    }

    /** The published state, or null if the boat has gone back to vanilla. Any thread. */
    @Nullable VehicleTree tree() {
        return this.turn.tree();
    }

    /** After the vanilla boat was given another pose. */
    void noteGiven() {
        this.position = this.boat.position();
        this.velocity = this.boat.getDeltaMovement();
        this.yRot = this.boat.getYRot();
        this.xRot = this.boat.getXRot();
    }

    /** Whether somebody put the vanilla boat elsewhere or turned it, such as a command or a piston. */
    boolean wasMoved() {
        return !this.boat.position().equals(this.position) || this.boat.getYRot() != this.yRot
                || this.boat.getXRot() != this.xRot;
    }

    /** Adds what has pushed the vanilla boat since the last call. */
    void collectPushes() {
        Vec3 current = this.boat.getDeltaMovement();
        if (!current.equals(this.velocity)) {
            this.impulse = this.impulse.add(current.subtract(this.velocity));
            this.velocity = current;
        }
    }
}
