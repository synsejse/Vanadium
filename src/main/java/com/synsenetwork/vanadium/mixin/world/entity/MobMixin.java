package com.synsenetwork.vanadium.mixin.world.entity;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.concurrent.Interactions;
import com.synsenetwork.vanadium.navigation.NavigationAccess;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.ConversionParams;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.navigation.PathNavigation;
import net.minecraft.world.entity.item.ItemEntity;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** What a mob does to items and targets in the entity wave, and when it looks for block changes near its path. */
@Mixin(Mob.class)
public abstract class MobMixin {
    @Shadow
    protected PathNavigation navigation;

    /** Before {@code tick()}, which some navigations override without calling the original. */
    @Inject(method = "serverAiStep", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/ai/navigation/PathNavigation;tick()V"))
    private void vanadium$lookForBlockChanges(CallbackInfo ci) {
        ((NavigationAccess) this.navigation).vanadium$lookForBlockChanges();
    }

    /**
     * Several mobs can reach for one item in the same tick while the item merges into another. Whatever
     * {@code pickUpItem} override runs, it owns the mob and the item, and is skipped when the item is
     * already gone or empty, or the mob was killed while it waited.
     */
    @WrapOperation(method = "aiStep", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/Mob;pickUpItem("
                    + "Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/item/ItemEntity;)V"))
    private void vanadium$takeItemOnce(Mob mob, ServerLevel level, ItemEntity item, Operation<Void> original) {
        VanadiumServer vanadium = VanadiumServer.instance();
        if (vanadium != null && vanadium.interactions().enterPair(item, Interactions.Write.PAIR)) {
            try {
                if (mob.isAlive() && !item.isRemoved() && !item.getItem().isEmpty()) {
                    original.call(mob, level, item);
                }
            } finally {
                vanadium.interactions().exitPair();
            }
        } else {
            original.call(mob, level, item);
        }
    }

    /**
     * A mob that turns into another in its own tick stays its own all the way. Each write to the new mob would
     * otherwise let others in, and one who kills the old mob then leaves both its loot and the new mob.
     */
    @WrapMethod(method = "convertTo(Lnet/minecraft/world/entity/EntityType;"
            + "Lnet/minecraft/world/entity/ConversionParams;Lnet/minecraft/world/entity/EntitySpawnReason;"
            + "Lnet/minecraft/world/entity/ConversionParams$AfterConversion;)Lnet/minecraft/world/entity/Mob;")
    private @Nullable Mob vanadium$convertWhole(EntityType<?> type, ConversionParams params, EntitySpawnReason reason,
                                                ConversionParams.AfterConversion<?> after, Operation<Mob> original) {
        Mob self = (Mob) (Object) this;
        boolean alive = self.isAlive();
        VanadiumServer vanadium = VanadiumServer.instance();
        if (vanadium == null || !vanadium.interactions().enterShared(Interactions.Write.OTHER)) {
            return original.call(type, params, reason, after);
        }

        boolean owned = vanadium.interactions().enter(self, Interactions.Write.OTHER);
        try {
            return alive && !self.isAlive() ? null : original.call(type, params, reason, after);
        } finally {
            if (owned) {
                vanadium.interactions().exit();
            }
            vanadium.interactions().exit();
        }
    }
}
