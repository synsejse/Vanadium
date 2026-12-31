package com.synsenetwork.vanadium.mixin.world.entity.animal.fox;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.concurrent.EntityOwnership;
import com.synsenetwork.vanadium.concurrent.OwnershipScope;
import net.minecraft.world.entity.PathfinderMob;
import net.minecraft.world.entity.ai.goal.MoveToBlockGoal;
import org.spongepowered.asm.mixin.Mixin;

/**
 * Foxes picking one bush in the same flat wave: the first gets the berries. Vanilla checks that the bush is ripe only
 * when the goal selector continues the goal, earlier in the tick, so the check is repeated here.
 */
@Mixin(targets = "net.minecraft.world.entity.animal.fox.Fox$FoxEatBerriesGoal")
public abstract class FoxEatBerriesGoalMixin extends MoveToBlockGoal {
    private FoxEatBerriesGoalMixin(PathfinderMob mob, double speedModifier, int searchRange) {
        super(mob, speedModifier, searchRange);
    }

    @WrapMethod(method = "onReachedTarget")
    private void vanadium$pickOnce(Operation<Void> original) {
        try (OwnershipScope scope = OwnershipScope.enterShared(EntityOwnership.Write.BLOCK)) {
            if (scope == null || this.isValidTarget(this.mob.level(), this.blockPos)) {
                original.call();
            }
        }
    }
}
