package com.synsenetwork.vanadium.spatial;

import org.jspecify.annotations.Nullable;

/** An entity's place in the {@link CrowdGrid} of its section. Server thread. */
public interface CrowdMemberAccess {
    /** Null while its section has no grid. */
    CrowdGrid.@Nullable Member<?> vanadium$crowdMember();

    /** Only for the grid. */
    void vanadium$setCrowdMember(CrowdGrid.@Nullable Member<?> member);
}
