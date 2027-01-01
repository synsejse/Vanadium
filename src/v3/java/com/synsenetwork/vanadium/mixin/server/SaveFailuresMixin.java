package com.synsenetwork.vanadium.mixin.server;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.synsenetwork.vanadium.save.SaveFailures;
import com.synsenetwork.vanadium.save.SaveFailuresAccess;
import com.synsenetwork.vanadium.save.SavedDataAccess;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.storage.SavedDataStorage;
import org.slf4j.Logger;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.concurrent.CompletableFuture;

/**
 * Owns the server's {@link SaveFailures}. Vanilla answers every save with success unless it throws, and a server that
 * stops leaves everything open after the first exception. Here the answer is false, and the stop goes through all
 * levels.
 */
@Mixin(MinecraftServer.class)
public abstract class SaveFailuresMixin implements SaveFailuresAccess {
    @Unique
    private static final String SERVER_DATA = "the data of the server";

    @Shadow
    @Final
    private static Logger LOGGER;

    @Unique
    private SaveFailures vanadium$saveFailures;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void vanadium$createSaveFailures(CallbackInfo ci) {
        this.vanadium$saveFailures = new SaveFailures();
    }

    @Override
    public SaveFailures vanadium$saveFailures() {
        return this.vanadium$saveFailures;
    }

    @WrapMethod(method = "saveAllChunks")
    private boolean vanadium$answerFailures(boolean silent, boolean flush, boolean force,
            Operation<Boolean> original) {
        // Of a level that was saved or closed by itself. The log has it.
        this.vanadium$saveFailures.takeFailed();

        boolean hasLevels = original.call(silent, flush, force);
        return !this.vanadium$saveFailures.takeFailed() && hasLevels;
    }

    /** Vanilla's call only logs the files that it can't write. The flush behind it tries them again and fails. */
    @WrapOperation(method = "saveAllChunks", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/storage/SavedDataStorage;saveAndJoin()V"))
    private void vanadium$flushData(SavedDataStorage storage, Operation<Void> original) {
        this.vanadium$saveFailures.attempt(SERVER_DATA, () -> {
            original.call(storage);
            ((SavedDataAccess) storage).vanadium$startFlush().join();
        });
    }

    @WrapOperation(method = "saveAllChunks", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/storage/SavedDataStorage;scheduleSave()"
                    + "Ljava/util/concurrent/CompletableFuture;"))
    private CompletableFuture<?> vanadium$scheduleData(SavedDataStorage storage,
            Operation<CompletableFuture<?>> original) {
        this.vanadium$saveFailures.attempt(SERVER_DATA, () -> original.call(storage));
        // Vanilla drops it.
        return CompletableFuture.completedFuture(null);
    }

    @WrapOperation(method = "stopServer", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/MinecraftServer;saveAllChunks(ZZZ)Z"))
    private boolean vanadium$closeAfterFailedSave(MinecraftServer server, boolean silent, boolean flush, boolean force,
            Operation<Boolean> original) {
        boolean isSaved = false;
        try {
            isSaved = original.call(server, silent, flush, force);
        } catch (RuntimeException e) {
            LOGGER.error("The last save of the server has ended early", e);
        }
        if (!isSaved) {
            LOGGER.error("The server stops, and not everything could be saved. Earlier messages have the reasons. It "
                    + "tries once more while it closes the levels. What fails then, too, is lost");
        }
        return isSaved;
    }

    /** Vanilla only goes on to the next level if it was an {@code IOException}. */
    @WrapOperation(method = "stopServer", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerLevel;close()V"))
    private void vanadium$closeOtherLevels(ServerLevel level, Operation<Void> original) {
        this.vanadium$saveFailures.attempt("what " + level.dimension().identifier() + " had left when it closed",
                () -> original.call(level));
    }

    /** Else the world would stay locked. */
    @WrapOperation(method = "stopServer", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/storage/SavedDataStorage;close()V"))
    private void vanadium$closeData(SavedDataStorage storage, Operation<Void> original) {
        this.vanadium$saveFailures.attempt(SERVER_DATA, () -> original.call(storage));
    }
}
