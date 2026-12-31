package com.synsenetwork.vanadium.mixin.world.entity.monster;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.synsenetwork.vanadium.concurrent.EntityOwnership;
import com.synsenetwork.vanadium.concurrent.OwnershipScope;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.MoverType;
import net.minecraft.world.entity.monster.Shulker;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** A shulker's lid pushes others aside. */
@Mixin(Shulker.class)
public abstract class ShulkerMixin {
    /** The opening lid moves who stands on it from where they are, which their own tick changes. */
    @WrapOperation(method = "onPeekAmountChange", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/Entity;move("
                    + "Lnet/minecraft/world/entity/MoverType;Lnet/minecraft/world/phys/Vec3;)V"))
    private void vanadium$pushAside(Entity entity, MoverType type, Vec3 step, Operation<Void> original) {
        try (OwnershipScope _ = OwnershipScope.enter(entity, EntityOwnership.Write.POSITION)) {
            original.call(entity, type, step);
        }
    }
}
