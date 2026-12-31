package com.synsenetwork.vanadium.mixin.world.entity.ai.goal;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.concurrent.EntityOwnership;
import com.synsenetwork.vanadium.concurrent.OwnershipScope;
import net.minecraft.world.entity.ai.goal.EatBlockGoal;
import net.minecraft.world.entity.ai.goal.Goal;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/** One block of grass feeds one sheep. */
@Mixin(EatBlockGoal.class)
public abstract class EatBlockGoalMixin extends Goal {
    @Shadow
    private int eatAnimationTick;

    /**
     * One block of grass feeds one sheep: the tick in which it bites looks at the block, eats it and grows its wool.
     */
    @WrapMethod(method = "tick")
    private void vanadium$biteOneAtATime(Operation<Void> original) {
        boolean bites = this.eatAnimationTick - 1 == this.adjustedTickDelay(4);
        try (OwnershipScope _ = bites ? OwnershipScope.enterShared(EntityOwnership.Write.BLOCK) : null) {
            original.call();
        }
    }
}
