package com.synsenetwork.vanadium.mixin.world.entity.ai.attributes;

import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.function.Consumer;

/**
 * Computes the value when it changes, on the thread that changes it. Vanilla computes it for the first reader, which
 * may be another entity's tick: that one can store an outdated value over the owner's change, and nothing corrects it
 * until the next change.
 */
@Mixin(AttributeInstance.class)
public abstract class AttributeInstanceMixin {
    @Shadow
    private boolean dirty;

    @Shadow
    private double cachedValue;

    @Shadow
    @Final
    private Consumer<AttributeInstance> onDirty;

    @Shadow
    protected abstract double calculateValue();

    @Inject(method = "<init>", at = @At("RETURN"))
    private void vanadium$computeFirstValue(CallbackInfo ci) {
        this.cachedValue = this.calculateValue();
        this.dirty = false;
    }

    /**
     * @author Vanadium
     * @reason Nothing is left to compute later, so the instance is never dirty.
     */
    @Overwrite
    protected void setDirty() {
        this.cachedValue = this.calculateValue();
        this.onDirty.accept((AttributeInstance) (Object) this);
    }
}
