package com.synsenetwork.vanadium.mixin.world.level.storage;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.save.SavedDataAccess;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.SavedDataType;
import net.minecraft.world.level.storage.SavedDataStorage;
import org.slf4j.Logger;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Vanilla takes data for saved as soon as it is encoded, only logs a write that fails, and calls a save done that found
 * nothing new while an earlier one is still being written. Here data stays unwritten until its file has it: the next
 * save tries again, a flush reports it, and who waits for a save waits for all of them.
 */
@Mixin(SavedDataStorage.class)
public abstract class SavedDataFlushMixin implements SavedDataAccess {
    @Shadow
    @Final
    private static Logger LOGGER;

    @Shadow
    @Final
    private Map<SavedDataType<?>, Optional<SavedData>> cache;

    /** Minecraft's chain: a save begins to write when the one before has ended. */
    @Shadow
    private CompletableFuture<?> pendingWriteFuture;

    /** What is being written, or could not be. Writers change it, and the server thread reads it. */
    @Unique
    private Set<SavedDataType<?>> vanadium$unwritten;

    @Shadow
    public abstract CompletableFuture<?> scheduleSave();

    @Inject(method = "<init>", at = @At("RETURN"))
    private void vanadium$createUnwritten(CallbackInfo ci) {
        this.vanadium$unwritten = ConcurrentHashMap.newKeySet();
    }

    @Inject(method = "scheduleSave", at = @At("HEAD"))
    private void vanadium$tryAgain(CallbackInfoReturnable<CompletableFuture<?>> cir) {
        for (SavedDataType<?> type : this.vanadium$unwritten) {
            Optional<SavedData> data = this.cache.get(type);
            if (data != null && data.isPresent()) {
                data.get().setDirty();
            }
        }
    }

    /** If one can't be encoded, vanilla drops what it has encoded before, which would count as saved. */
    @WrapMethod(method = "collectDirtyTagsToSave")
    private Map<SavedDataType<?>, CompoundTag> vanadium$keepDirty(
            Operation<Map<SavedDataType<?>, CompoundTag>> original) {
        List<SavedData> dirty = new ArrayList<>();
        for (Optional<SavedData> data : this.cache.values()) {
            if (data.isPresent() && data.get().isDirty()) {
                dirty.add(data.get());
            }
        }

        try {
            return original.call();
        } catch (RuntimeException e) {
            for (SavedData data : dirty) {
                data.setDirty();
            }
            throw e;
        }
    }

    @WrapMethod(method = "tryWrite")
    private void vanadium$beginWrite(SavedDataType<?> type, CompoundTag tag, Operation<Void> original) {
        this.vanadium$unwritten.add(type);
        try {
            original.call(type, tag);
        } catch (RuntimeException e) {
            // In vanilla's chain, this would keep every later save from being written.
            LOGGER.error("Could not save data of {}", type.id(), e);
        }
    }

    /** Vanilla only gets here without an exception. */
    @Inject(method = "tryWrite", at = @At(value = "INVOKE", shift = At.Shift.AFTER,
            target = "Lnet/minecraft/nbt/NbtIo;writeCompressed(Lnet/minecraft/nbt/CompoundTag;"
                    + "Ljava/nio/file/Path;)V"))
    private void vanadium$endWrite(SavedDataType<?> type, CompoundTag tag, CallbackInfo ci) {
        this.vanadium$unwritten.remove(type);
    }

    @WrapMethod(method = "saveAndJoin")
    private void vanadium$joinEarlierSaves(Operation<Void> original) {
        original.call();
        this.pendingWriteFuture.join();
    }

    @Override
    public CompletableFuture<Void> vanadium$startFlush() {
        this.scheduleSave();
        CompletableFuture<Void> checked = this.pendingWriteFuture.thenRun(() -> {
            if (!this.vanadium$unwritten.isEmpty()) {
                throw new IllegalStateException("These could not be written: " + this.vanadium$unwritten.stream()
                        .map(type -> type.id().toString()).toList());
            }
        });
        // A later save begins after the check, which would take its writes for failed, and runs whatever it finds.
        this.pendingWriteFuture = checked.handle((_, _) -> null);
        return checked;
    }
}
