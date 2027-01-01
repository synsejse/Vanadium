package com.synsenetwork.vanadium.vehicle;

import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;

/**
 * Where a boat has put one of its riders.
 *
 * @param position the middle of the rider's underside
 * @param yRot     of its body, in degrees; its head turns as far from there as it can
 */
record RiderSeat(Vec3 position, float yRot) {
    private static final float DEGREES = (float) (Math.PI / 180.0);

    /** From the boat's middle, forwards, in blocks. */
    private static final float FRONT_OFFSET = 0.2F;
    private static final float BACK_OFFSET = -0.6F;
    private static final float ANIMAL_OFFSET = 0.2F;

    /** All seats in the order of the riders: {@code AbstractBoat.positionRider}. */
    static List<RiderSeat> arrange(BoatTraits traits, List<Rider> riders, Vec3 position, float yRot) {
        List<RiderSeat> seats = new ArrayList<>(riders.size());
        for (int i = 0; i < riders.size(); i++) {
            Rider rider = riders.get(i);
            float offset = traits.singleRiderOffset();
            if (riders.size() > 1) {
                offset = i == 0 ? FRONT_OFFSET : BACK_OFFSET;
                if (rider.animal()) {
                    offset += ANIMAL_OFFSET;
                }
            }

            Vec3 attached = position.add(new Vec3(0.0, traits.rideHeight(), offset).yRot(-yRot * DEGREES));
            boolean across = rider.animal() && riders.size() == traits.maxRiders();
            seats.add(new RiderSeat(new Vec3(attached.x, attached.y - rider.attachHeight(), attached.z),
                    across ? yRot + rider.sideYaw() : yRot));
        }
        return List.copyOf(seats);
    }
}
