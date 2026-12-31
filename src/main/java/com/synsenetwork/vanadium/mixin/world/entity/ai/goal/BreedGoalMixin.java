package com.synsenetwork.vanadium.mixin.world.entity.ai.goal;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.concurrent.Interactions;
import net.minecraft.world.entity.ai.goal.BreedGoal;
import net.minecraft.world.entity.animal.Animal;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Both parents run this goal and reach the birth tick together. Vanilla's first parent
 * resets both, which stops the second; here the birth owns both parents and the second sees that reset.
 */
@Mixin(BreedGoal.class)
public abstract class BreedGoalMixin {
    @Shadow
    @Final
    protected Animal animal;

    @Shadow
    protected Animal partner;

    /** The call, not the method: turtles and foxes have their own. */
    @WrapOperation(method = "tick", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/ai/goal/BreedGoal;breed()V"))
    private void vanadium$breedOnce(BreedGoal goal, Operation<Void> original) {
        Animal other = this.partner;
        VanadiumServer vanadium = VanadiumServer.instance();
        if (vanadium != null && other != null && vanadium.interactions().enterPair(other, Interactions.Write.PAIR)) {
            try {
                if (this.animal.isInLove() && other.isInLove()) {
                    original.call(goal);
                }
            } finally {
                vanadium.interactions().exitPair();
            }
        } else {
            original.call(goal);
        }
    }
}
