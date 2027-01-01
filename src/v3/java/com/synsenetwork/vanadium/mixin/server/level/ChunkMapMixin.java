package com.synsenetwork.vanadium.mixin.server.level;

import com.synsenetwork.vanadium.light.LightEngineAccess;
import com.synsenetwork.vanadium.light.LightTurns;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ThreadedLevelLightEngine;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.concurrent.CompletableFuture;

/**
 * Lets a chunk go only once the light near it is settled. Otherwise it would be saved with light that no later save
 * corrects.
 */
@Mixin(ChunkMap.class)
public abstract class ChunkMapMixin {
    @Shadow
    @Final
    private ThreadedLevelLightEngine lightEngine;

    /** Vanilla asks for the holder's save dependencies next. If they change until they are done, it gets here again. */
    @Inject(method = "scheduleUnload", at = @At("HEAD"))
    private void vanadium$settleLight(long pos, ChunkHolder holder, CallbackInfo ci) {
        LightTurns turns = ((LightEngineAccess) this.lightEngine).vanadium$lightTurns();
        CompletableFuture<?> unfinished = turns == null ? null : turns.beforeUnload(pos);
        if (unfinished != null) {
            ((ChunkHolderInvoker) holder).vanadium$addSaveDependency(unfinished);
        }
    }
}
