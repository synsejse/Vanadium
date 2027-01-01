package com.synsenetwork.vanadium.interest;

import net.minecraft.core.SectionPos;
import net.minecraft.world.entity.Entity;

/** A vehicle is shown as far as the passenger that is shown farthest. Server thread for entities in a level. */
public final class PassengerRanges {
    private PassengerRanges() {
    }

    /** @param own the entity's range without passengers, in blocks as the result */
    static int widest(Entity entity, int own) {
        int widest = own;
        if (entity.getPassengers().isEmpty()) {
            return widest;
        }

        for (Entity passenger : entity.getIndirectPassengers()) {
            widest = Math.max(widest, SectionPos.sectionToBlockCoord(passenger.getType().clientTrackingRange()));
        }
        return widest;
    }

    /**
     * After the vehicle got or lost a passenger, which also counts for what the vehicle rides on. Entities that aren't
     * in a level yet can have passengers on any thread, but those have no member.
     */
    public static void update(Entity vehicle) {
        Entity current = vehicle;
        while (current != null) {
            InterestMember member = ((InterestedEntityAccess) current).vanadium$interest();
            if (member != null) {
                member.setRange(widest(current, member.tracker().vanadium$range()));
            }
            current = current.getVehicle();
        }
    }
}
