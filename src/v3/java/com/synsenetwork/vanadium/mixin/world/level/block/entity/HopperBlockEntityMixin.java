package com.synsenetwork.vanadium.mixin.world.level.block.entity;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.machine.HopperAccess;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/** Simple hoppers have turns of their own, which vanilla's tick would do again. */
@Mixin(HopperBlockEntity.class)
public abstract class HopperBlockEntityMixin implements HopperAccess {
    @Shadow
    private int cooldownTime;

    @Shadow
    private long tickedGameTime;

    @WrapMethod(method = "pushItemsTick")
    private static void vanadium$tickMachine(Level level, BlockPos pos, BlockState state, HopperBlockEntity hopper,
                                             Operation<Void> original) {
        WorldSimulation simulation = level instanceof ServerLevel serverLevel ? WorldSimulation.of(serverLevel) : null;
        if (simulation == null || !simulation.machines().tick(pos, state, hopper)) {
            original.call(level, pos, state, hopper);
        }
    }

    @Override
    public int vanadium$cooldown() {
        return this.cooldownTime;
    }

    @Override
    public void vanadium$setCooldown(int ticks) {
        this.cooldownTime = ticks;
    }

    @Override
    public long vanadium$tickedGameTime() {
        return this.tickedGameTime;
    }

    @Override
    public void vanadium$setTickedGameTime(long gameTime) {
        this.tickedGameTime = gameTime;
    }
}
