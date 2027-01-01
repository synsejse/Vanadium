package com.synsenetwork.vanadium.boundary.mixin.world.level.chunk.storage;

import com.synsenetwork.vanadium.boundary.WorkerBoundary;
import net.minecraft.world.level.chunk.storage.SimpleRegionStorage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.concurrent.CompletableFuture;

/** Chunks, entities and points of interest are all saved through this. */
@Mixin(SimpleRegionStorage.class)
public abstract class SimpleRegionStorageGuardMixin {
    @Inject(method = "write(Lnet/minecraft/world/level/ChunkPos;"
            + "Ljava/util/function/Supplier;)Ljava/util/concurrent/CompletableFuture;", at = @At("HEAD"))
    private void vanadium$guardWrite(CallbackInfoReturnable<CompletableFuture<Void>> cir) {
        WorkerBoundary.keepOut("SimpleRegionStorage.write");
    }
}
