package com.synsenetwork.vanadium.navigation;

import java.util.concurrent.atomic.AtomicBoolean;

/** Per-mob navigation index state, mixed into {@code Mob}. */
public interface NavigationState {
    /** Indexed in {@code areas}, newly added, or bounded-length fallback: must re-index on movement/path edits. */
    byte BOUNDS_INDEXED = 0;

    /** Vanilla predicate with no active path after refresh: pathless movement/ticks cannot affect block updates. */
    byte BOUNDS_EMPTY = 1;

    /** Custom {@code shouldRecomputePath} override: permanently in {@code unbounded}, never needs re-indexing. */
    byte BOUNDS_CUSTOM_UNBOUNDED = 2;

    /** True while the mob belongs to its level's {@link NavigationIndex}. */
    boolean vanadium$navigationMember();

    void vanadium$setNavigationMember(boolean member);

    /** Set when the mob has been queued as dirty since the last refresh. */
    AtomicBoolean vanadium$navigationDirty();

    /** Last refreshed index classification for skipping redundant invalidations on pathless or unbounded mobs. */
    byte vanadium$navigationBoundsState();

    void vanadium$setNavigationBoundsState(byte state);
}
