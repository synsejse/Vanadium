package com.synsenetwork.vanadium.mixin.world.level.storage;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.chunk.WorldBorderCacheAccess;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.SavedDataType;
import net.minecraft.world.level.storage.SavedDataStorage;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Cached reads are lock-free: misses, writes and save snapshots keep one monitor, which is never held while
 * waiting for disk IO. The synchronized miss path lives in a {@code @Unique} helper so the JIT inlines cache
 * hits in {@code computeIfAbsent} and {@code get} without allocating MixinExtras' {@code Operation}.
 */
@Mixin(SavedDataStorage.class)
public abstract class SavedDataStorageMixin implements WorldBorderCacheAccess {
    @Shadow
    @Final
    @Mutable
    private Map<SavedDataType<?>, Optional<SavedData>> cache;

    @Unique
    private volatile @Nullable Runnable vanadium$worldBorderInvalidator;

    /** Installed explicitly: Mixin may drop shadow-field initializers once the class adds fields of its own. */
    @Inject(method = "<init>", at = @At("RETURN"))
    private void vanadium$install(CallbackInfo ci) {
        cache = new ConcurrentHashMap<>();
    }

    @Override
    public void vanadium$setWorldBorderInvalidator(Runnable invalidator) {
        this.vanadium$worldBorderInvalidator = invalidator;
    }

    @SuppressWarnings("unchecked")
    @WrapMethod(method = "computeIfAbsent")
    private <T extends SavedData> T vanadium$computeIfAbsent(SavedDataType<T> type, Operation<T> original) {
        Optional<SavedData> cached = cache.get(type);
        if (cached != null && cached.isPresent()) {
            return (T) cached.get();
        }
        return this.vanadium$readLocked(type, original);
    }

    @SuppressWarnings("unchecked")
    @WrapMethod(method = "get")
    private <T extends SavedData> T vanadium$get(SavedDataType<T> type, Operation<T> original) {
        Optional<SavedData> cached = cache.get(type);
        if (cached != null && cached.isPresent()) {
            return (T) cached.get();
        }
        return this.vanadium$readLocked(type, original);
    }

    @Unique
    private synchronized <T extends SavedData> T vanadium$readLocked(SavedDataType<T> type, Operation<T> original) {
        return original.call(type);
    }

    @WrapMethod(method = "set")
    private synchronized <T extends SavedData> void set(SavedDataType<T> type, T data, Operation<Void> original) {
        original.call(type, data);
        if (type == WorldBorder.TYPE) {
            Runnable invalidator = this.vanadium$worldBorderInvalidator;
            if (invalidator != null) invalidator.run();
        }
    }

    @WrapMethod(method = "scheduleSave")
    private synchronized CompletableFuture<?> scheduleSave(Operation<CompletableFuture<?>> original) {
        return original.call();
    }
}
