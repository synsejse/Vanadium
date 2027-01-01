package com.synsenetwork.vanadium.mixin.world.level.levelgen.structure;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.synsenetwork.vanadium.collections.ConcurrentLongSet;
import it.unimi.dsi.fastutil.longs.Long2BooleanMaps;
import it.unimi.dsi.fastutil.longs.Long2BooleanOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.world.level.levelgen.structure.StructureCheck;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Map;
import java.util.function.Function;

/**
 * C2ME synchronizes {@code loadedChunks} and the outer {@code featureChecks} map on {@link StructureCheck},
 * but leaves {@code chunksWithoutStartsInStorage} and the inner per-structure {@code Long2BooleanMap}s
 * unsynchronized. Guard both so async locate threads can call {@code checkStart} alongside chunk loads.
 */
@Mixin(StructureCheck.class)
public abstract class StructureCheckMixin {
    @Shadow
    @Final
    @Mutable
    private LongSet chunksWithoutStartsInStorage;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void vanadium$installConcurrentStorageMissSet(CallbackInfo ci) {
        ConcurrentLongSet concurrent = new ConcurrentLongSet();
        concurrent.addAll(this.chunksWithoutStartsInStorage);
        this.chunksWithoutStartsInStorage = concurrent;
    }

    @WrapOperation(method = "checkStart", at = @At(value = "INVOKE",
            target = "Ljava/util/Map;computeIfAbsent(Ljava/lang/Object;Ljava/util/function/Function;)"
                    + "Ljava/lang/Object;"))
    private Object vanadium$synchronizeFeatureCheckMap(Map<?, ?> map, Object key, Function<?, ?> factory,
                                                       Operation<Object> original) {
        return original.call(map, key,
                (Function<Object, Object>) _ -> Long2BooleanMaps.synchronize(new Long2BooleanOpenHashMap()));
    }
}
