package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.live.Reflection;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.SectionStorage;

import java.lang.reflect.Method;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * What C2ME calls to unload a column of points of interest. It merges these methods into vanilla's classes; reflective,
 * since C2ME is not on the compile path.
 */
final class C2MEPoiUnload {
    private static final Method SHOULD_UNLOAD =
            Reflection.method(PoiManager.class, "c2me$shouldUnloadPoi", ChunkPos.class);

    private static final Method UNLOAD = Reflection.method(SectionStorage.class, "c2me$unloadPoi", ChunkPos.class);
    private static final String CONFIG = "com.ishland.c2me.rewrites.chunksystem.common.Config";

    private final PoiManager poi;

    /** Fails, rather than skipping its checks, when this run's C2ME unloads no points of interest. */
    C2MEPoiUnload(PoiManager poi) {
        this.poi = poi;
        try {
            Class<?> config = Class.forName(CONFIG, true, PoiManager.class.getClassLoader());
            check(Reflection.<Boolean>get(Reflection.field(config, "allowPOIUnloading"), null),
                    "chunkSystem.allowPOIUnloading is off in this run's config/c2me.toml");
        } catch (ClassNotFoundException e) {
            throw new AssertionError("this C2ME has no " + CONFIG, e);
        }
    }

    /** Whether the column must stay, by C2ME's own check or Vanadium's veto. */
    boolean isKept(ChunkPos chunk) {
        return !Reflection.<Boolean>call(SHOULD_UNLOAD, this.poi, chunk);
    }

    void unload(ChunkPos chunk) {
        Reflection.call(UNLOAD, this.poi, chunk);
    }
}
