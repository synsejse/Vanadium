package com.synsenetwork.vanadium.interest;

import org.jspecify.annotations.Nullable;

/** An entity's place in the {@link InterestIndex} of its level. Server thread. */
public interface InterestedEntityAccess {
    /** Null while no players can see the entity: it isn't in a level, or in a chunk that isn't accessible. */
    @Nullable InterestMember vanadium$interest();

    /** Only for {@link ChunkInterest}. */
    void vanadium$setInterest(@Nullable InterestMember member);
}
