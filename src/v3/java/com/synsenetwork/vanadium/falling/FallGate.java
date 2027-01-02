package com.synsenetwork.vanadium.falling;

import net.minecraft.world.phys.Vec3;

import java.util.UUID;

/**
 * Called by every turn that has worked out a falling block's next tick and not published it yet. Only tests have one
 * that does something: it holds the turn of the block that it is about, and with it that turn's worker.
 */
@FunctionalInterface
public interface FallGate {
    FallGate OPEN = (_, _, _) -> {
    };

    /**
     * On the turn's worker.
     *
     * @param published where the block is published
     * @param planned   where the turn would put it, which nobody sees before it is published
     */
    void drafted(UUID block, Vec3 published, Vec3 planned);
}
