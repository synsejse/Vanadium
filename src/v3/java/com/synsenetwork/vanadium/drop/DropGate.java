package com.synsenetwork.vanadium.drop;

import net.minecraft.world.phys.Vec3;

import java.util.UUID;

/**
 * Called by every turn that has worked out an item's next tick and not published it yet. Only tests have one that does
 * something: it holds the turn of the item that it is about, and with it that turn's worker.
 */
@FunctionalInterface
public interface DropGate {
    DropGate OPEN = (_, _, _) -> {
    };

    /**
     * On the turn's worker.
     *
     * @param published where the item is published
     * @param planned   where the turn would put it, which nobody sees before it is published
     */
    void drafted(UUID drop, Vec3 published, Vec3 planned);
}
