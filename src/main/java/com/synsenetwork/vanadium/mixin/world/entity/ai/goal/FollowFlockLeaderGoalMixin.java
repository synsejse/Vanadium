package com.synsenetwork.vanadium.mixin.world.entity.ai.goal;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.world.entity.ai.goal.FollowFlockLeaderGoal;
import net.minecraft.world.entity.animal.fish.AbstractSchoolingFish;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/**
 * A fish that looks for a school has all fish around it that are in none follow one of them, which counts them. Two
 * that look at once would claim the same fish, and the counts would never be right again. So one after the other joins
 * or leaves.
 */
@Mixin(FollowFlockLeaderGoal.class)
public abstract class FollowFlockLeaderGoalMixin {
    @Shadow
    private int nextStartTick;

    /** It looks once in ten seconds. */
    @WrapMethod(method = "canUse")
    private boolean vanadium$joinInTurn(Operation<Boolean> original) {
        if (this.nextStartTick > 0) {
            return original.call();
        }

        synchronized (AbstractSchoolingFish.class) {
            return original.call();
        }
    }

    @WrapMethod(method = "stop")
    private void vanadium$leaveInTurn(Operation<Void> original) {
        synchronized (AbstractSchoolingFish.class) {
            original.call();
        }
    }
}
