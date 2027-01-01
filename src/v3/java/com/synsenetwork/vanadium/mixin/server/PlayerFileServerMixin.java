package com.synsenetwork.vanadium.mixin.server;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.playerfile.PlayerFiles;
import com.synsenetwork.vanadium.playerfile.PlayerFilesAccess;
import com.synsenetwork.vanadium.playerfile.UserCacheAccess;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.Services;
import net.minecraft.world.level.storage.PlayerDataStorage;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Owns the server's {@link PlayerFiles}. Vanilla's saves end with the players on the disk, which now only holds for
 * those that ask for it: {@code /save-all flush} and the last save of a server that stops.
 */
@Mixin(MinecraftServer.class)
public abstract class PlayerFileServerMixin implements PlayerFilesAccess {
    @Shadow
    @Final
    protected PlayerDataStorage playerDataStorage;

    @Shadow
    @Final
    protected Services services;

    @Unique
    private PlayerFiles vanadium$playerFiles;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void vanadium$createPlayerFiles(CallbackInfo ci) {
        this.vanadium$playerFiles = new PlayerFiles((MinecraftServer) (Object) this, this.playerDataStorage);
        // Minecraft's test server has another kind, without a file.
        if (this.services.nameToIdCache() instanceof UserCacheAccess userCache) {
            userCache.vanadium$saveTo(this.vanadium$playerFiles);
        }
    }

    @Override
    public PlayerFiles vanadium$playerFiles() {
        return this.vanadium$playerFiles;
    }

    /** The players are written while vanilla saves the levels. */
    @WrapMethod(method = "saveEverything")
    private boolean vanadium$flushPlayerFiles(boolean silent, boolean flush, boolean force,
            Operation<Boolean> original) {
        boolean saved = original.call(silent, flush, force);
        if (!flush || this.vanadium$playerFiles.isClosed()) {
            return saved;
        }
        return this.vanadium$playerFiles.flush() && saved;
    }

    /** After the last save of the players and before vanilla gives up its lock on the world. */
    @Inject(method = "stopServer", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/storage/SavedDataStorage;close()V"))
    private void vanadium$closePlayerFiles(CallbackInfo ci) {
        this.vanadium$playerFiles.close();
    }

    /** Also if the server failed while it stopped, and didn't get that far. */
    @WrapMethod(method = "stopServer")
    private void vanadium$closePlayerFilesAnyway(Operation<Void> original) {
        try {
            original.call();
        } finally {
            this.vanadium$playerFiles.close();
        }
    }
}
