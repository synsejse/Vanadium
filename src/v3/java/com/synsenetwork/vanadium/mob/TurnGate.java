package com.synsenetwork.vanadium.mob;

import net.minecraft.world.phys.Vec3;

import java.util.UUID;

/**
 * Called by every turn that has worked out a mob's next state and not claimed anything yet. Only tests have one that
 * does something: it holds the turn of the mob that it is about, and with it that turn's worker.
 */
@FunctionalInterface
public interface TurnGate {
    TurnGate OPEN = (_, _, _) -> {
    };

    /**
     * On the turn's worker.
     *
     * @param published where everybody sees the mob
     * @param planned   where the turn would put it, which nobody sees before it is published
     */
    void drafted(UUID mob, Vec3 published, Vec3 planned);

    /** A sheep's turn has chosen the block to eat but has not claimed it or the sheep. */
    default void bite(UUID mob) {
    }

    /** A completed simulation turn, excluding refused plans and handbacks to vanilla. On the same worker. */
    default void published(UUID mob) {
    }
}
