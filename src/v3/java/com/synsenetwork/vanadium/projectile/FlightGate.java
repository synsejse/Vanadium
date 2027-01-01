package com.synsenetwork.vanadium.projectile;

import net.minecraft.world.phys.BlockHitResult;
import org.jspecify.annotations.Nullable;

import java.util.UUID;

/**
 * Called by every turn that has traced a step of an arrow, before the server thread can have the answer. Only tests
 * have one that does something.
 */
@FunctionalInterface
public interface FlightGate {
    FlightGate OPEN = (_, _) -> {
    };

    /**
     * On the turn's worker.
     *
     * @param hit where the step ends, which can be a miss; null if only vanilla can say
     */
    void traced(UUID arrow, @Nullable BlockHitResult hit);
}
