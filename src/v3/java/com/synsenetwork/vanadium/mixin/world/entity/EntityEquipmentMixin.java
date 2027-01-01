package com.synsenetwork.vanadium.mixin.world.entity;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.world.entity.EntityEquipment;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

import java.util.EnumMap;

/**
 * Vanilla goes through the slots even if nothing was ever put in one, and mobs with turns ask in every tick. A slot
 * that was emptied stays in the map, and its stack can be filled again in place, so then vanilla has to look.
 */
@Mixin(EntityEquipment.class)
public abstract class EntityEquipmentMixin {
    @Shadow
    @Final
    private EnumMap<EquipmentSlot, ItemStack> items;

    @WrapMethod(method = "isEmpty")
    private boolean vanadium$skipUnusedSlots(Operation<Boolean> original) {
        return this.items.isEmpty() || original.call();
    }
}
