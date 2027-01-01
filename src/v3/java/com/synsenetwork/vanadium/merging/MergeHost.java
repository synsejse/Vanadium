package com.synsenetwork.vanadium.merging;

import org.jspecify.annotations.Nullable;

/**
 * The live items. An interface so that tests of {@link PublishedMerges} need no world. Server thread.
 *
 * @param <E> an item entity, by identity
 */
interface MergeHost<E> {
    /** The item as it is now, or null if it merges with nothing, such as one that is full, gone or never picked up. */
    @Nullable MergeItem capture(E entity);

    /** The object that has its items. Another one means that somebody has replaced them, even by as many. */
    Object stackOf(E entity);

    /** Whether the captured item is still good enough to be found by others. Asked in each tick, so it is cheap. */
    boolean isNear(E entity, MergeItem captured);

    /** Whether {@link #capture} would return the same, except for the place. */
    boolean isExactly(E entity, MergeItem captured);

    /** Whether the asking one is near enough to merge with the other. */
    boolean reaches(E asker, E other);

    /** Merges the second into the first as vanilla does. It changes nothing if one of them has gone. */
    void merge(E survivor, E absorbed);
}
