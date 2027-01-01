package com.synsenetwork.vanadium.mixin.world.entity.item;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.pickup.ItemEntityAccess;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

import java.util.UUID;

/** Vanilla moves the stack into the inventory at the touch. Here a turn of the player works out what fits. */
@Mixin(ItemEntity.class)
public abstract class ItemEntityMixin implements ItemEntityAccess {
    @Shadow
    private int pickupDelay;

    @Shadow
    private @Nullable UUID target;

    @Override
    public int vanadium$pickupDelay() {
        return this.pickupDelay;
    }

    @Override
    public @Nullable UUID vanadium$target() {
        return this.target;
    }

    @WrapMethod(method = "playerTouch")
    private void vanadium$pickUp(Player player, Operation<Void> original) {
        ItemEntity entity = (ItemEntity) (Object) this;
        WorldSimulation simulation = entity.level() instanceof ServerLevel level ? WorldSimulation.of(level) : null;
        if (simulation == null || !simulation.pickups().touch(entity, player)) {
            original.call(player);
        }
    }
}
