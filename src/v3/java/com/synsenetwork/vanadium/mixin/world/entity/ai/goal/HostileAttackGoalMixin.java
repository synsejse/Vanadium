package com.synsenetwork.vanadium.mixin.world.entity.ai.goal;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.PathfinderMob;
import net.minecraft.world.entity.ai.goal.MeleeAttackGoal;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

/**
 * The goal only counts the ticks since its own hits. A mob that vanilla gets back in the middle of a fight has just hit
 * for its turns, and would hit again at once.
 */
@Mixin(MeleeAttackGoal.class)
public abstract class HostileAttackGoalMixin {
    @Shadow
    @Final
    protected PathfinderMob mob;

    @ModifyReturnValue(method = "isTimeToAttack", at = @At("RETURN"))
    private boolean vanadium$waitAfterLastHit(boolean isTime) {
        if (!isTime || !(this.mob.level() instanceof ServerLevel level)) {
            return isTime;
        }
        WorldSimulation simulation = WorldSimulation.of(level);
        return simulation == null || simulation.mobs().ticksUntilAttack(this.mob) == 0;
    }
}
