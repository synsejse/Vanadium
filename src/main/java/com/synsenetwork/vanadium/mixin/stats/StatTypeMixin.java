package com.synsenetwork.vanadium.mixin.stats;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.stats.Stat;
import net.minecraft.stats.StatFormatter;
import net.minecraft.stats.StatType;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** The statistics of a type are made when first asked for, which any player's tick may do. */
@Mixin(StatType.class)
public abstract class StatTypeMixin<T> {
    @Shadow
    @Final
    @Mutable
    private Map<T, Stat<T>> map;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void vanadium$install(CallbackInfo ci) {
        this.map = new ConcurrentHashMap<>();
    }

    /** {@code computeIfAbsent} locks the bin of a key that is not its first; every player asks for the same few. */
    @WrapMethod(method = "get(Ljava/lang/Object;Lnet/minecraft/stats/StatFormatter;)Lnet/minecraft/stats/Stat;")
    private Stat<T> vanadium$getKnown(T value, StatFormatter formatter, Operation<Stat<T>> original) {
        Stat<T> known = this.map.get(value);
        return known != null ? known : original.call(value, formatter);
    }
}
