package com.synsenetwork.vanadium.mixin.world.level.storage;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.chunk.WorldBorderCacheAccess;
import com.synsenetwork.vanadium.io.SavedDataAccess;
import net.minecraft.util.Util;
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

import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Cached reads are lock-free: misses, writes and save snapshots keep one monitor, which is never held while
 * waiting for disk IO. The synchronized miss path lives in a {@code @Unique} helper so the JIT inlines cache
 * hits in {@code computeIfAbsent} and {@code get} without allocating MixinExtras' {@code Operation}.
 */
@Mixin(SavedDataStorage.class)
public abstract class SavedDataStorageMixin implements WorldBorderCacheAccess, SavedDataAccess {
    @Shadow
    @Final
    @Mutable
    private Map<SavedDataType<?>, Optional<SavedData>> cache;

    @Unique
    private volatile @Nullable Runnable vanadium$worldBorderInvalidator;

    /** What the {@code io} pool is reading. */
    @Unique
    private final Set<SavedDataType<?>> vanadium$reading = ConcurrentHashMap.newKeySet();

    @Shadow
    private <T extends SavedData> @Nullable T readSavedData(SavedDataType<T> type) {
        throw new AssertionError();
    }

    /** Installed explicitly: Mixin may drop shadow-field initializers once the class adds fields of its own. */
    @Inject(method = "<init>", at = @At("RETURN"))
    private void vanadium$install(CallbackInfo ci) {
        this.cache = new ConcurrentHashMap<>();
    }

    @Override
    public void vanadium$setWorldBorderInvalidator(Runnable invalidator) {
        this.vanadium$worldBorderInvalidator = invalidator;
    }

    @SuppressWarnings("unchecked")
    @WrapMethod(method = "computeIfAbsent")
    private <T extends SavedData> T vanadium$computeIfAbsent(SavedDataType<T> type, Operation<T> original) {
        Optional<SavedData> cached = this.cache.get(type);
        if (cached != null && cached.isPresent()) {
            return (T) cached.get();
        }
        return this.vanadium$readLocked(type, original);
    }

    @SuppressWarnings("unchecked")
    @WrapMethod(method = "get")
    private <T extends SavedData> T vanadium$get(SavedDataType<T> type, Operation<T> original) {
        Optional<SavedData> cached = this.cache.get(type);
        if (cached != null && cached.isPresent()) {
            return (T) cached.get();
        }
        return this.vanadium$readLocked(type, original);
    }

    /**
     * Reads without the monitor. Whoever needs the data at once meanwhile reads it as well, and what is cached first
     * counts.
     */
    @Override
    @SuppressWarnings("unchecked")
    public <T extends SavedData> @Nullable T vanadium$getOrRead(SavedDataType<T> type) {
        Optional<SavedData> cached = this.cache.get(type);
        if (cached != null) {
            return (T) cached.orElse(null);
        }
        if (!this.vanadium$reading.add(type)) {
            return null;
        }

        Util.ioPool().execute(() -> {
            try {
                Optional<SavedData> read = Optional.ofNullable(this.readSavedData(type));
                synchronized (this) {
                    this.cache.putIfAbsent(type, read);
                }
            } finally {
                this.vanadium$reading.remove(type);
            }
        });
        return null;
    }

    @Unique
    private synchronized <T extends SavedData> T vanadium$readLocked(SavedDataType<T> type, Operation<T> original) {
        return original.call(type);
    }

    @WrapMethod(method = "set")
    private synchronized <T extends SavedData> void vanadium$set(SavedDataType<T> type, T data,
                                                                 Operation<Void> original) {
        original.call(type, data);
        if (type == WorldBorder.TYPE) {
            Runnable invalidator = this.vanadium$worldBorderInvalidator;
            if (invalidator != null) {
                invalidator.run();
            }
        }
    }

    @WrapMethod(method = "scheduleSave")
    private synchronized CompletableFuture<?> vanadium$scheduleSave(Operation<CompletableFuture<?>> original) {
        return original.call();
    }
}
