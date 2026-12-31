package com.synsenetwork.vanadium.mixin.world.entity.ai.goal;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Cancellable;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.concurrent.Interactions;
import net.minecraft.world.entity.ai.goal.LlamaFollowCaravanGoal;
import net.minecraft.world.entity.animal.equine.Llama;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Caravans form and break up while other llamas tick. */
@Mixin(LlamaFollowCaravanGoal.class)
public abstract class LlamaFollowCaravanGoalMixin {
    /**
     * Two llamas that reach the end of a caravan in the same tick: one follows it, and the other can follow that one
     * next.
     */
    @WrapOperation(method = "canUse", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/animal/equine/Llama;joinCaravan("
                    + "Lnet/minecraft/world/entity/animal/equine/Llama;)V"))
    private void vanadium$joinFreeEnd(Llama llama, Llama end, Operation<Void> original,
                                      @Cancellable CallbackInfoReturnable<Boolean> cir) {
        VanadiumServer vanadium = VanadiumServer.instance();
        boolean scoped = vanadium != null && vanadium.interactions().enterPair(end, Interactions.Write.PAIR);
        try {
            if (scoped && end.hasCaravanTail()) {
                cir.setReturnValue(false);
            } else {
                original.call(llama, end);
            }
        } finally {
            if (scoped) {
                vanadium.interactions().exitPair();
            }
        }
    }

    /** Vanilla reads each llama's head twice and fails when that llama leaves the caravan in between. */
    @WrapMethod(method = "firstIsLeashed")
    private boolean vanadium$firstIsLeashed(Llama llama, int counter, Operation<Boolean> original) {
        VanadiumServer vanadium = VanadiumServer.instance();
        if (vanadium == null || !vanadium.interactions().isActive()) {
            return original.call(llama, counter);
        }

        Llama head = llama.getCaravanHead();
        while (head != null && counter <= LlamaFollowCaravanGoal.CARAVAN_LIMIT) {
            if (head.isLeashed()) {
                return true;
            }

            head = head.getCaravanHead();
            counter++;
        }
        return false;
    }
}
