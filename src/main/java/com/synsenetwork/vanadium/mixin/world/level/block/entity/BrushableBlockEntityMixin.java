package com.synsenetwork.vanadium.mixin.world.level.block.entity;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.concurrent.EntityOwnership;
import com.synsenetwork.vanadium.concurrent.OwnershipScope;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BrushableBlockEntity;
import org.spongepowered.asm.mixin.Mixin;

/** Two players brushing one block: the second finds what the first did, so its loot is rolled and dropped once. */
@Mixin(BrushableBlockEntity.class)
public abstract class BrushableBlockEntityMixin {
    @WrapMethod(method = "brush")
    private boolean vanadium$brushOneAtATime(long gameTime, ServerLevel level, LivingEntity user, Direction direction,
                                             ItemStack brush, Operation<Boolean> original) {
        try (OwnershipScope _ = OwnershipScope.enterShared(EntityOwnership.Write.BLOCK)) {
            return original.call(gameTime, level, user, direction, brush);
        }
    }
}
