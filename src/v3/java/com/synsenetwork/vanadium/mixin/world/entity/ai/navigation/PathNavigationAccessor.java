package com.synsenetwork.vanadium.mixin.world.entity.ai.navigation;

import net.minecraft.world.entity.ai.navigation.PathNavigation;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

/** What limits a mob's own searches for a path, so that a detached one has the same limits. Server thread. */
@Mixin(PathNavigation.class)
public interface PathNavigationAccessor {
    @Invoker("canUpdatePath")
    boolean vanadium$canUpdatePath();

    /** In blocks. */
    @Invoker("getMaxPathLength")
    float vanadium$maxPathLength();

    @Accessor("maxVisitedNodesMultiplier")
    float vanadium$maxVisitedNodesMultiplier();
}
