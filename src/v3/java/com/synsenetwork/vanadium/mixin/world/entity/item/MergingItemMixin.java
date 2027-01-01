package com.synsenetwork.vanadium.mixin.world.entity.item;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.merging.MergingItemAccess;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Every item of a pile searches the level for the others and merges with them at once. Here turns do the search. */
@Mixin(ItemEntity.class)
public abstract class MergingItemMixin implements MergingItemAccess {
    @Shadow
    private boolean isMergable() {
        throw new AssertionError();
    }

    @Shadow
    private static void merge(ItemEntity toItem, ItemStack toStack, ItemEntity fromItem, ItemStack fromStack) {
        throw new AssertionError();
    }

    @Override
    public boolean vanadium$isMergable() {
        return this.isMergable();
    }

    @Override
    public void vanadium$absorb(ItemEntity other) {
        ItemEntity entity = (ItemEntity) (Object) this;
        merge(entity, entity.getItem(), other, other.getItem());
    }

    /** From the item's tick, and after a teleport. */
    @WrapMethod(method = "mergeWithNeighbours")
    private void vanadium$searchInTurn(Operation<Void> original) {
        ItemEntity entity = (ItemEntity) (Object) this;
        WorldSimulation simulation = entity.level() instanceof ServerLevel level ? WorldSimulation.of(level) : null;
        if (simulation == null || !simulation.merges().ask(entity)) {
            original.call();
        }
    }

    /** Vanilla's searches see an item wherever it has moved. Turns only see what was published of it. */
    @Inject(method = "tick", at = @At("TAIL"))
    private void vanadium$trackForMerges(CallbackInfo ci) {
        ItemEntity entity = (ItemEntity) (Object) this;
        WorldSimulation simulation = entity.level() instanceof ServerLevel level ? WorldSimulation.of(level) : null;
        if (simulation != null) {
            simulation.merges().track(entity);
        }
    }
}
