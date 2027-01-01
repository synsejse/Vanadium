package com.synsenetwork.vanadium.light;

import net.minecraft.world.level.chunk.DataLayer;
import org.jspecify.annotations.Nullable;

/** The light of one kind that a vanilla engine works on. Light thread; {@link LightEngineAccess} has the rules. */
public interface LightStorageAccess {
    @Nullable DataLayer vanadium$light(long section);

    void vanadium$setLight(long section, DataLayer light);
}
