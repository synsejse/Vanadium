package com.synsenetwork.vanadium.mixin.world.level.entity;

import com.synsenetwork.vanadium.collections.ConcurrentIntObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntityLookup;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Collections;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Entities are looked up, added and removed by any worker. */
@Mixin(EntityLookup.class)
public abstract class EntityLookupMixin<T extends EntityAccess> {
    @Shadow
    @Final
    @Mutable
    private Int2ObjectMap<T> byId;

    @Shadow
    @Final
    @Mutable
    private Map<UUID, T> byUuid;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void vanadium$install(CallbackInfo ci) {
        this.byId = new ConcurrentIntObjectMap<>();
        this.byUuid = new ConcurrentHashMap<>();
    }

    /** Keep the visible entity view read-only while exposing its size for spawn preparation. */
    @Inject(method = "getAllEntities", at = @At("HEAD"), cancellable = true)
    private void vanadium$getAllEntities(CallbackInfoReturnable<Iterable<T>> ci) {
        ci.setReturnValue(Collections.unmodifiableCollection(this.byId.values()));
    }
}
