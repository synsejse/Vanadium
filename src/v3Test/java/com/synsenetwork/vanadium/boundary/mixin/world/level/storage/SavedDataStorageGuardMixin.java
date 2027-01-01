package com.synsenetwork.vanadium.boundary.mixin.world.level.storage;

import com.synsenetwork.vanadium.boundary.WorkerBoundary;
import net.minecraft.world.level.storage.SavedDataStorage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.concurrent.CompletableFuture;

/** A save collects what the server thread changes. */
@Mixin(SavedDataStorage.class)
public abstract class SavedDataStorageGuardMixin {
    @Inject(method = "scheduleSave", at = @At("HEAD"))
    private void vanadium$guardSave(CallbackInfoReturnable<CompletableFuture<?>> cir) {
        WorkerBoundary.keepOut("SavedDataStorage.scheduleSave");
    }
}
