package com.synsenetwork.vanadium.mixin.server.level;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.synsenetwork.vanadium.save.SaveFailuresAccess;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.storage.SavedDataStorage;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Closes a level's chunk files also if the last save before that fails. Closing them tries all failed writes again, so
 * vanilla's early end would lose what can still be written. If that fails, too, the level's entities are still closed.
 */
@Mixin(ServerChunkCache.class)
public abstract class ChunkSourceClosingMixin {
    @Shadow
    @Final
    private ServerLevel level;

    @WrapOperation(method = "close", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerChunkCache;save(Z)V"))
    private void vanadium$saveBeforeClose(ServerChunkCache chunks, boolean flush, Operation<Void> original) {
        this.vanadium$attempt("the chunks of ", () -> original.call(chunks, flush));
    }

    @WrapOperation(method = "close", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/storage/SavedDataStorage;close()V"))
    private void vanadium$closeData(SavedDataStorage storage, Operation<Void> original) {
        this.vanadium$attempt("the data of ", () -> original.call(storage));
    }

    @WrapOperation(method = "close", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ChunkMap;close()V"))
    private void vanadium$closeChunks(ChunkMap chunks, Operation<Void> original) {
        this.vanadium$attempt("the chunk files of ", () -> original.call(chunks));
    }

    @Unique
    private void vanadium$attempt(String part, Runnable save) {
        SaveFailuresAccess.of(this.level.getServer()).attempt(part + this.level.dimension().identifier(), save);
    }
}
