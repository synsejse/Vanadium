package com.synsenetwork.vanadium.mixin.world.entity.ai.behavior;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.synsenetwork.vanadium.poi.WalkToTarget;
import net.minecraft.world.entity.ai.behavior.MoveToTargetSink;
import net.minecraft.world.entity.ai.behavior.VillagerGoalPackages;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Vanilla searches for the path to a villager's walk target within its tick, and again when the target moves. */
@Mixin(VillagerGoalPackages.class)
public abstract class VillagerGoalPackagesMixin {
    /** Babies have another one besides, in the package for playing. */
    @ModifyExpressionValue(method = "getCorePackage", at = @At(value = "NEW",
            target = "net/minecraft/world/entity/ai/behavior/MoveToTargetSink"))
    private static MoveToTargetSink vanadium$searchOnWorkers(MoveToTargetSink original) {
        return new WalkToTarget();
    }
}
