package com.synsenetwork.vanadium.orb;

import net.minecraft.world.phys.Vec3;

import java.util.UUID;

/**
 * Called by every turn that has worked out an orb's next tick and not published it yet. Only tests have one that does
 * something: it holds the turn of the orb that it is about, and with it that turn's worker.
 */
@FunctionalInterface
public interface OrbGate {
    OrbGate OPEN = (_, _, _) -> {
    };

    /**
     * On the turn's worker.
     *
     * @param published where the orb is published
     * @param planned   where the turn would put it, which nobody sees before it is published
     */
    void drafted(UUID orb, Vec3 published, Vec3 planned);
}
