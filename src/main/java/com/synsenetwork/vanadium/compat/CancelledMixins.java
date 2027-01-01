package com.synsenetwork.vanadium.compat;

import com.bawnorton.mixinsquared.api.MixinCanceller;

import java.util.List;
import java.util.Set;

/**
 * Cancels the mixins of C2ME and Lithium that Vanadium cannot tick with. MixinSquared asks it, through the
 * "mixinsquared" entrypoint; C2ME, which is required, brings that along.
 */
public final class CancelledMixins implements MixinCanceller {
    private static final Set<String> CANCELLED = Set.of(
            // C2ME's thread detection rejects ticks on workers, which are safe here.
            "com.ishland.c2me.fixes.general.threading_issues.mixin.asynccatchers.MixinThreadedAnvilChunkStorage",
            "com.ishland.c2me.fixes.worldgen.threading_issues.mixin.threading_detections.random_instances.MixinWorld",

            // Vanadium's mixins of the same names do what these two of Lithium do, so the options that need them stay
            // on. The first keeps lists that another thread reads while they change, the second goes over vanilla's map
            // of sections, which is empty.
            "net.caffeinemc.mods.lithium.mixin.chunk.entity_class_groups.ClassInstanceMultiMapMixin",
            "net.caffeinemc.mods.lithium.mixin.minimal_nonvanilla.spawning.EntitySectionStorageMixin");

    @Override
    public boolean shouldCancel(List<String> targetClassNames, String mixinClassName) {
        return CANCELLED.contains(mixinClassName);
    }
}
