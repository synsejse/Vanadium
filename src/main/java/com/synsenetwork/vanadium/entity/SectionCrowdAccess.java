package com.synsenetwork.vanadium.entity;

import net.minecraft.world.level.entity.EntityAccess;

/** An entity section's {@link SectionCrowd}; set when its storage creates it, before it is published. */
public interface SectionCrowdAccess<T extends EntityAccess> {
    void vanadium$setCrowd(SectionCrowd<T> crowd);
}
