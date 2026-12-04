package com.synsenetwork.vanadium.mixin.world.entity.ai.navigation;

import com.synsenetwork.vanadium.navigation.NavigationIndex;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.navigation.PathNavigation;
import net.minecraft.world.level.pathfinder.Path;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(PathNavigation.class)
public abstract class PathNavigationMixin {
    @Shadow @Final protected Mob mob;

    @Inject(method = {"tick", "stop"}, at = @At("HEAD"))
    private void invalidateNavigation(CallbackInfo ci) {
        NavigationIndex.invalidateIfActive(mob);
    }

    @Inject(method = "recomputePath", at = @At("HEAD"))
    private void invalidateRecompute(CallbackInfo ci) {
        NavigationIndex.invalidateRecompute(mob);
    }

    @Inject(method = "moveTo(Lnet/minecraft/world/level/pathfinder/Path;D)Z", at = @At("HEAD"))
    private void invalidatePath(@Nullable Path path, double speed, CallbackInfoReturnable<Boolean> cir) {
        NavigationIndex.invalidatePathChange(mob, path);
    }
}
