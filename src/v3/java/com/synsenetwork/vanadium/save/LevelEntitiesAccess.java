package com.synsenetwork.vanadium.save;

/** Hands out the entity manager of a {@code ServerLevel}. */
public interface LevelEntitiesAccess {
    EntitySavesAccess vanadium$entitySaves();
}
