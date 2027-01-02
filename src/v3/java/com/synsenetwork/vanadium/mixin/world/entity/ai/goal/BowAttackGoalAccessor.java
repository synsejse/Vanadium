package com.synsenetwork.vanadium.mixin.world.entity.ai.goal;

import net.minecraft.world.entity.ai.goal.RangedBowAttackGoal;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** The wait between two shots, which goes on when a skeleton gets turns of its own or loses them. Server thread. */
@Mixin(RangedBowAttackGoal.class)
public interface BowAttackGoalAccessor {
    /** How many ticks are left until the next draw. 0 or less if it may begin. */
    @Accessor("attackTime")
    int vanadium$attackTime();

    @Accessor("attackTime")
    void vanadium$setAttackTime(int ticks);

    /** In ticks, from a shot to the next draw. */
    @Accessor("attackIntervalMin")
    int vanadium$attackInterval();
}
