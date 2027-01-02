package com.synsenetwork.vanadium.mixin.world.entity.monster.skeleton;

import net.minecraft.world.entity.ai.goal.RangedBowAttackGoal;
import net.minecraft.world.entity.monster.skeleton.AbstractSkeleton;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** The goal with which a skeleton shoots, whether or not it runs. It knows when the next draw may begin. */
@Mixin(AbstractSkeleton.class)
public interface SkeletonBowAccessor {
    @Accessor("bowGoal")
    RangedBowAttackGoal<AbstractSkeleton> vanadium$bowGoal();
}
