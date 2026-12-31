package com.synsenetwork.vanadium.mixin.world.level.lighting;

import com.synsenetwork.vanadium.collections.ConcurrentLongObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.lighting.LayerLightSectionStorage;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.lang.invoke.VarHandle;

/** Queued light sections that other threads read without waiting for the light thread. */
@Mixin(LayerLightSectionStorage.class)
public abstract class LayerLightSectionStorageMixin {
    /** So many sections must have been queued before a new map is worth it. */
    @Unique
    private static final int VANADIUM$LEAST_QUEUED = 4096;

    @Shadow
    @Final
    @Mutable
    protected Long2ObjectMap<DataLayer> queuedSections;

    /** Sections queued since the map was new, so it has no more used slots. Belongs to the light thread. */
    @Unique
    private int vanadium$queued;

    /**
     * Only the light thread writes to it, but whoever saves or sends a chunk reads it, once per section. Vanilla locks
     * the map for each access, so the server thread waited for the light thread there.
     */
    @Inject(method = "<init>", at = @At("RETURN"))
    private void vanadium$installConcurrentQueue(CallbackInfo ci) {
        this.queuedSections = new ConcurrentLongObjectMap<>();
    }

    @Inject(method = "queueSectionData", at = @At("HEAD"))
    private void vanadium$countQueued(long sectionNode, @Nullable DataLayer data, CallbackInfo ci) {
        if (data != null) {
            this.vanadium$queued++;
        }
    }

    /**
     * The map keeps the slots of removed sections, and vanilla's loop over what is queued visits them all: 0.3 ms for
     * every light update after 10,000 chunks had been loaded. So the light thread starts a new map when nearly
     * everything has left the old one.
     */
    @Inject(method = "markNewInconsistencies", at = @At("RETURN"))
    private void vanadium$forgetRemoved(CallbackInfo ci) {
        if (this.vanadium$queued < VANADIUM$LEAST_QUEUED) {
            return;
        }

        int left = this.queuedSections.size();
        if (left > this.vanadium$queued / 4) {
            return;
        }

        this.vanadium$queued = left;
        Long2ObjectMap<DataLayer> next = new ConcurrentLongObjectMap<>(left);
        next.putAll(this.queuedSections);
        // Whoever finds the new map finds all of it.
        VarHandle.releaseFence();
        this.queuedSections = next;
    }
}
