package com.synsenetwork.vanadium.mixin.world.entity;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.concurrent.EntityOwnership;
import com.synsenetwork.vanadium.concurrent.OwnershipScope;
import com.synsenetwork.vanadium.navigation.NavigationAccess;
import net.minecraft.world.entity.ConversionParams;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.navigation.PathNavigation;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** When a mob looks for block changes near its path, and how it turns into another in the entity wave. */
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
        try (OwnershipScope _ = OwnershipScope.enterShared(EntityOwnership.Write.OTHER);
                OwnershipScope _ = OwnershipScope.enter(self, EntityOwnership.Write.OTHER)) {
            return alive && !self.isAlive() ? null : original.call(type, params, reason, after);
        }
    }
}
