package com.synsenetwork.vanadium.mixin.world.entity.item;

import com.synsenetwork.vanadium.blast.PrimedTntAccess;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.item.PrimedTnt;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Vanilla removes the TNT and searches for its targets at once. Here it stays until a turn has found them. */
@Mixin(PrimedTnt.class)
public abstract class PrimedTntMixin implements PrimedTntAccess {
    @Shadow
    private boolean usedPortal;

    @Shadow
    private float explosionPower;

    @Shadow
    private void explode() {
        throw new AssertionError();
    }

    @Shadow
    public abstract int getFuse();

    @Override
    public float vanadium$explosionPower() {
        return this.explosionPower;
    }

    @Override
    public boolean vanadium$usedPortal() {
        return this.usedPortal;
    }

    @Override
    public void vanadium$explode() {
        this.explode();
    }

    /** TNT that waits doesn't move, or its blast would begin somewhere else than it was traced. */
    @Inject(method = "tick", at = @At("HEAD"), cancellable = true)
    private void vanadium$wait(CallbackInfo ci) {
        if (this.getFuse() <= 0 && this.vanadium$hold()) {
            ci.cancel();
        }
    }

    /** The tick in which the fuse burns down, after its last move. */
    @Inject(method = "tick", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/item/PrimedTnt;discard()V"), cancellable = true)
    private void vanadium$beginWaiting(CallbackInfo ci) {
        if (this.vanadium$hold()) {
            ci.cancel();
        }
    }

    @Unique
    private boolean vanadium$hold() {
        PrimedTnt tnt = (PrimedTnt) (Object) this;
        WorldSimulation world = tnt.level() instanceof ServerLevel level ? WorldSimulation.of(level) : null;
        return world != null && world.blasts().hold(tnt);
    }
}
