package com.synsenetwork.vanadium.mixin.server;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.save.WorldSaves;
import com.synsenetwork.vanadium.save.WorldSavesAccess;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelStorageSource;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Owns the server's {@link WorldSaves} and lets them get on after each tick. Vanilla's own saves of the whole server
 * never run beside theirs: an autosave comes later, and a flushed save waits for them first.
 */
@Mixin(MinecraftServer.class)
public abstract class WorldSavesMixin implements WorldSavesAccess {
    @Shadow
    @Final
    protected LevelStorageSource.LevelStorageAccess storageSource;

    @Unique
    private WorldSaves vanadium$worldSaves;

    @Shadow
    private void autoSave() {
        throw new AssertionError();
    }

    @Inject(method = "<init>", at = @At("RETURN"))
    private void vanadium$createWorldSaves(CallbackInfo ci) {
        this.vanadium$worldSaves = new WorldSaves((MinecraftServer) (Object) this, this.storageSource);
    }

    @Override
    public WorldSaves vanadium$worldSaves() {
        return this.vanadium$worldSaves;
    }

    /** Every return, because an empty server that pauses leaves early. */
    @Inject(method = "tickServer", at = @At("RETURN"))
    private void vanadium$tickWorldSaves(CallbackInfo ci) {
        this.vanadium$worldSaves.tick();
        if (this.vanadium$worldSaves.takePostponedAutosave()) {
            this.autoSave();
        }
    }

    @WrapMethod(method = "autoSave")
    private void vanadium$postponeAutosave(Operation<Void> original) {
        if (!this.vanadium$worldSaves.postponeAutosave()) {
            original.call();
        }
    }

    @WrapMethod(method = "saveEverything")
    private boolean vanadium$finishBeforeFlush(boolean silent, boolean flush, boolean force,
            Operation<Boolean> original) {
        if (flush) {
            this.vanadium$worldSaves.finish();
        }
        return original.call(silent, flush, force);
    }

    /**
     * Who asked for the save still hears of its end. By now the turns have ended and Minecraft finishes the generation
     * that chunks may wait for.
     */
    @Inject(method = "stopServer", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/network/ServerConnectionListener;stop()V"))
    private void vanadium$finishBeforeStop(CallbackInfo ci) {
        this.vanadium$worldSaves.finish();
    }
}
