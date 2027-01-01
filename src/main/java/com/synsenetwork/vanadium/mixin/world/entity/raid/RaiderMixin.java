package com.synsenetwork.vanadium.mixin.world.entity.raid;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.concurrent.Interactions;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.raid.Raider;
import org.spongepowered.asm.mixin.Mixin;

/** Raiders also take the banner from their banner goal, outside the pickup step that {@code MobMixin} covers. */
@Mixin(Raider.class)
public abstract class RaiderMixin {
    @WrapMethod(method = "pickUpItem")
    private void vanadium$takeBannerOnce(ServerLevel level, ItemEntity item, Operation<Void> original) {
        VanadiumServer vanadium = VanadiumServer.instance();
        if (vanadium != null && vanadium.interactions().enterPair(item, Interactions.Write.PAIR)) {
            try {
                if (((Raider) (Object) this).isAlive() && !item.isRemoved() && !item.getItem().isEmpty()) {
                    original.call(level, item);
                }
            } finally {
                vanadium.interactions().exitPair();
            }
        } else {
            original.call(level, item);
        }
    }
}
