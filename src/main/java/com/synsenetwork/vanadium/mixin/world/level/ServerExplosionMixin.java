package com.synsenetwork.vanadium.mixin.world.level;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.concurrent.Interactions;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ServerExplosion;
import org.spongepowered.asm.mixin.Mixin;

import java.util.List;

/** Explosions change blocks one at a time. */
@Mixin(ServerExplosion.class)
public abstract class ServerExplosionMixin {
    /**
     * Only the changes to blocks are one shared write. What an explosion hurts and pushes has scopes of its own, and
     * waiting for them in here would wait for those who want to change a block next.
     */
    @WrapMethod(method = {"interactWithBlocks", "createFire"})
    private void vanadium$changeBlocks(List<BlockPos> blocks, Operation<Void> original) {
        VanadiumServer vanadium = VanadiumServer.instance();
        boolean scoped = vanadium != null && vanadium.interactions().enterShared(Interactions.Write.EXPLOSION);
        try {
            original.call(blocks);
        } finally {
            if (scoped) {
                vanadium.interactions().exit();
            }
        }
    }
}
