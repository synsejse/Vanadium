package com.synsenetwork.vanadium.mixin.world.level.block;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.BlockUtil;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.NetherPortalBlock;
import net.minecraft.world.level.portal.TeleportTransition;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/** Vanilla's place for a traveller in a portal that is known already. Both sides have to be loaded. Server thread. */
@Mixin(NetherPortalBlock.class)
public interface PortalTravelInvoker {
    @Invoker("getDimensionTransitionFromExit")
    static TeleportTransition vanadium$transition(Entity entity, BlockPos entry, BlockUtil.FoundRectangle exitPortal,
                                                  ServerLevel target,
                                                  TeleportTransition.PostTeleportTransition afterwards) {
        throw new AssertionError();
    }
}
