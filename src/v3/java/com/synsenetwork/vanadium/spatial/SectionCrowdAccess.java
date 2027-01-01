package com.synsenetwork.vanadium.spatial;

import net.minecraft.world.level.entity.EntityAccess;

/** The {@link SectionCrowd} of an entity section. */
public interface SectionCrowdAccess<T extends EntityAccess> {
    /** For tests. */
    SectionCrowd<T> vanadium$crowd();
}
