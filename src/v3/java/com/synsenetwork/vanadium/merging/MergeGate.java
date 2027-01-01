package com.synsenetwork.vanadium.merging;

import java.util.UUID;

/**
 * The steps at which a search can meet changes by others: between the cells that it reads, and once it has chosen the
 * items to merge and not reserved them yet. Only tests have one that does something: it holds the turn of the item that
 * it is about, and with it that turn's worker.
 */
@FunctionalInterface
public interface MergeGate {
    MergeGate OPEN = (_, _) -> {
    };

    /**
     * On the turn's worker. Once per attempt.
     *
     * @param survivor the item that gets what the others have; the asker itself or another
     */
    void decided(UUID asker, UUID survivor);

    /** On the turn's worker. After each read of a cell that had something in it. */
    default void sampled(UUID asker) {
    }
}
