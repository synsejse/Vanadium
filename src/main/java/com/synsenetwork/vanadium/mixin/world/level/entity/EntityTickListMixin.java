package com.synsenetwork.vanadium.mixin.world.level.entity;

import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.collections.ConcurrentIntObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.EntityTickList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Tick lists in concurrent maps that are never swapped, and whose changes reach {@code PersistentTickTasks}. */
@Mixin(EntityTickList.class)
public abstract class EntityTickListMixin {
    @Shadow
    private Int2ObjectMap<Entity> active;

    @Shadow
    private Int2ObjectMap<Entity> passive;

    /** Installed explicitly: Mixin may drop shadow-field initializers once the class adds fields of its own. */
    @Inject(method = "<init>", at = @At("RETURN"))
    private void vanadium$install(CallbackInfo ci) {
        this.active = new ConcurrentIntObjectMap<>();
        this.passive = new ConcurrentIntObjectMap<>();
    }

    /** Never swaps the maps: {@code EntityStage} reads {@code active} directly. */
    @Inject(method = "ensureActiveIsNotIterated", at = @At(value = "HEAD"), cancellable = true)
    private void vanadium$keepMaps(CallbackInfo ci) {
        ci.cancel();
    }

    /** Adds and removes (from any thread, also during waves) reach the persistent tasks at the next dispatch. */
    @Inject(method = {"add", "remove"}, at = @At("RETURN"))
    private void vanadium$changed(Entity entity, CallbackInfo ci) {
        VanadiumServer vanadium = VanadiumServer.instance();
        if (vanadium != null && entity.level() instanceof ServerLevel) {
            vanadium.frame().getEntities().getTasks().changed(entity);
        }
    }
}
