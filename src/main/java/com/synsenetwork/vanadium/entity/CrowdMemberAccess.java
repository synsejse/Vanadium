package com.synsenetwork.vanadium.entity;

import org.jspecify.annotations.Nullable;

/** An entity's registration in its section's {@link CrowdGrid}, if that section is indexed. */
public interface CrowdMemberAccess {
    CrowdGrid.@Nullable Member<?> vanadium$crowdMember();

    /** Only under the grid's monitor. */
    void vanadium$setCrowdMember(CrowdGrid.@Nullable Member<?> member);
}
