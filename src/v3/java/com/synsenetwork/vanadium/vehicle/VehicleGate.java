package com.synsenetwork.vanadium.vehicle;

import net.minecraft.world.phys.Vec3;

import java.util.UUID;

/**
 * Called by every turn that has worked out where a boat and its riders go and not published it yet. Only tests have one
 * that does something: it holds the turn of the boat that it is about, and with it that turn's worker.
 */
@FunctionalInterface
public interface VehicleGate {
    VehicleGate OPEN = (_, _, _) -> {
    };

    /**
     * On the turn's worker.
     *
     * @param published where everybody sees the boat
     * @param planned   where the turn would put it, which nobody sees before it is published
     */
    void drafted(UUID boat, Vec3 published, Vec3 planned);

    /** After a turn has moved the boat, but not if it was refused or gave the boat back. On the same worker. */
    default void published(UUID boat) {
    }
}
