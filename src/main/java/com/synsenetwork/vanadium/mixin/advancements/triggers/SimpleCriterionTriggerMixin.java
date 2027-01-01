package com.synsenetwork.vanadium.mixin.advancements.triggers;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.advancements.triggers.SimpleCriterionTrigger;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;

import java.util.function.Predicate;

/**
 * In 26.3 {@code SimpleCriterionTrigger} holds no listener map of its own; every trigger reads and mutates
 * only the target player's {@code PlayerAdvancements}. Synchronizing per player instead of on the singleton
 * trigger ({@code SyncAllMixin}) removes cross-player contention on per-tick triggers like {@code TICK}
 * while keeping concurrent triggers for the same player safe alongside {@code PlayerAdvancements}.
 */
@Mixin(SimpleCriterionTrigger.class)
public abstract class SimpleCriterionTriggerMixin<T extends SimpleCriterionTrigger.SimpleInstance> {
    @WrapMethod(method = "trigger")
    private void vanadium$triggerPerPlayer(ServerPlayer player, Predicate<T> testTrigger, Operation<Void> original) {
        synchronized (player.getAdvancements()) {
            original.call(player, testTrigger);
        }
    }
}
