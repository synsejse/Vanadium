package com.synsenetwork.vanadium.vehicle;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.vehicle.boat.AbstractBoat;

import java.util.List;

/**
 * Gives the riders of a boat the seats that its turn has found, in place of vanilla's {@code positionRider}. Only while
 * the live boat is where the turn has put it and has the same riders in the same order. Server thread.
 */
public final class SeatedRiders {
    private final VehicleTree tree;
    private int placed;

    SeatedRiders(VehicleTree tree) {
        this.tree = tree;
    }

    /** Returns whether the rider has its seat; if not, vanilla has to find it. */
    public boolean place(AbstractBoat boat, Entity entity, Entity.MoveFunction move) {
        List<Rider> riders = this.tree.riders();
        int index = boat.getPassengers().indexOf(entity);
        if (index < 0 || boat.getPassengers().size() != riders.size()
                || !riders.get(index).uuid().equals(entity.getUUID())
                || !boat.position().equals(this.tree.pose().position())
                || boat.getYRot() != this.tree.pose().yRot()) {
            return false;
        }

        RiderSeat seat = this.tree.seats().get(index);
        move.accept(entity, seat.position().x, seat.position().y, seat.position().z);
        if (!riders.get(index).turnsFreely()) {
            entity.setYBodyRot(seat.yRot());
            entity.setYRot(seat.yRot());
            // Only mobs ride boats that have turns.
            ((Mob) entity).clampHeadRotationToBody();
        }
        this.placed++;
        return true;
    }

    /** How many riders have got their seats so. */
    int placed() {
        return this.placed;
    }
}
