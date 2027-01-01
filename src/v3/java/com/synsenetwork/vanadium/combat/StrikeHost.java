package com.synsenetwork.vanadium.combat;

import org.jspecify.annotations.Nullable;

/**
 * The live attacker and target of one strike. An interface so that tests of {@link PublishedCombat} need no world.
 * Server thread.
 */
interface StrikeHost {
    /** Whether both are still there and alive, in reach of each other, and the same item is in the attacker's hand. */
    boolean isPossible();

    /** As it is now, or null if only vanilla knows what it does. */
    @Nullable Weapon weapon();

    /** As it is now, or null if only vanilla knows what a hit does to it. */
    @Nullable Target target();

    /** The target's {@code tickCount}. */
    int targetTick();

    /**
     * Carries the strike out. Called at most once.
     *
     * @param blow what is used in place of vanilla's arithmetic, or null if vanilla has to work it out
     */
    void land(@Nullable Blow blow);
}
