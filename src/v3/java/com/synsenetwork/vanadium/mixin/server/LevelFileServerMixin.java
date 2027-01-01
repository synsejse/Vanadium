package com.synsenetwork.vanadium.mixin.server;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.synsenetwork.vanadium.save.LevelDataAccess;
import com.synsenetwork.vanadium.save.LevelFile;
import com.synsenetwork.vanadium.save.LevelFileAccess;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelStorageSource;
import net.minecraft.world.level.storage.WorldData;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.UUID;

/**
 * Vanilla's saves write {@code level.dat} and ask the disk for its free space on the server thread. Here the
 * {@link LevelFile} does both, and only a flushed save waits for it.
 */
@Mixin(MinecraftServer.class)
public abstract class LevelFileServerMixin implements LevelFileAccess {
    @Shadow
    @Final
    protected LevelStorageSource.LevelStorageAccess storageSource;

    @Shadow
    public abstract void sendLowDiskSpaceWarning();

    @Inject(method = "<init>", at = @At("RETURN"))
    private void vanadium$openLevelFile(CallbackInfo ci) {
        ((LevelDataAccess) this.storageSource).vanadium$openLevelFile();
    }

    @Override
    public @Nullable LevelFile vanadium$levelFile() {
        return ((LevelDataAccess) this.storageSource).vanadium$levelFile();
    }

    @WrapOperation(method = "saveAllChunks", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/storage/LevelStorageSource$LevelStorageAccess;saveDataTag("
                    + "Lnet/minecraft/world/level/storage/WorldData;Ljava/util/UUID;)V"))
    private void vanadium$saveLevelFile(LevelStorageSource.LevelStorageAccess storage, WorldData data,
            @Nullable UUID player, Operation<Void> original) {
        LevelFile file = this.vanadium$levelFile();
        if (file == null) {
            original.call(storage, data, player);
            return;
        }
        file.save(data, player);
    }

    /** The file is written while vanilla waits for the server's other data. */
    @WrapMethod(method = "saveAllChunks")
    private boolean vanadium$flushLevelFile(boolean silent, boolean flush, boolean force,
            Operation<Boolean> original) {
        LevelFile file = this.vanadium$levelFile();
        boolean saved = original.call(silent, flush, force);
        if (!flush || file == null) {
            return saved;
        }
        return file.flush() && saved;
    }

    /** The write of {@code level.dat} is followed by this check, and the next tick gives the warning. */
    @WrapOperation(method = "saveEverything", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/MinecraftServer;warnOnLowDiskSpace()V"))
    private void vanadium$leaveSpaceCheck(MinecraftServer server, Operation<Void> original) {
        if (this.vanadium$levelFile() == null) {
            original.call(server);
        }
    }

    /** Every return, because an empty server that pauses leaves early. */
    @Inject(method = "tickServer", at = @At("RETURN"))
    private void vanadium$warnOnLowSpace(CallbackInfo ci) {
        LevelFile file = this.vanadium$levelFile();
        if (file != null && file.takeSpaceWarning()) {
            this.sendLowDiskSpaceWarning();
        }
    }

    /** Also if the server failed while it stopped, and didn't get to the world's own close. */
    @WrapMethod(method = "stopServer")
    private void vanadium$closeLevelFileAnyway(Operation<Void> original) {
        try {
            original.call();
        } finally {
            ((LevelDataAccess) this.storageSource).vanadium$closeLevelFile();
        }
    }
}
