package com.synsenetwork.vanadium.mixin.world.entity.ai.behavior;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.concurrent.Interactions;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.AgeableMob;
import net.minecraft.world.entity.ai.behavior.AnimalMakeLove;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.animal.Animal;
import org.spongepowered.asm.mixin.Mixin;

import java.util.Optional;

/**
 * Both parents run this behaviour, and whichever gives birth clears the other's breed
 * target. Each step owns both; the second parent finds its target cleared and stops instead of giving
 * birth again (or reading a memory that is gone).
 */
@Mixin(AnimalMakeLove.class)
public abstract class AnimalMakeLoveMixin {
    @WrapMethod(method = "tick(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/animal/Animal;J)V")
    private void vanadium$withPartner(ServerLevel level, Animal body, long time, Operation<Void> original) {
        VanadiumServer vanadium = VanadiumServer.instance();
        Optional<AgeableMob> partner = body.getBrain().getMemory(MemoryModuleType.BREED_TARGET);
        if (vanadium != null && partner.isPresent()
                && vanadium.interactions().enterPair(partner.get(), Interactions.Write.PAIR)) {
            try {
                if (body.getBrain().hasMemoryValue(MemoryModuleType.BREED_TARGET)) {
                    original.call(level, body, time);
                }
            } finally {
                vanadium.interactions().exitPair();
            }
        } else {
            original.call(level, body, time);
        }
    }
}
