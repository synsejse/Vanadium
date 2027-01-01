package com.synsenetwork.vanadium.mixin.world.entity.ai.navigation;

import com.synsenetwork.vanadium.poi.WalkRoute;
import com.synsenetwork.vanadium.poi.WalkRouteAccess;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.ai.navigation.PathNavigation;
import net.minecraft.world.level.pathfinder.Path;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Vanilla's navigation remembers the goal of its last own search: it returns its path to whoever asks for that goal,
 * and searches for it again when a block near the path changes. A route from a detached search has to replace that
 * goal, and a changed block must not bring the search back to the server thread.
 */
@Mixin(PathNavigation.class)
public abstract class WalkRouteMixin implements WalkRouteAccess {
    @Shadow
    protected @Nullable Path path;

    @Shadow
    protected boolean hasDelayedRecomputation;

    @Shadow
    private @Nullable BlockPos targetPos;

    @Shadow
    private int reachRange;

    /** The last one, also after the navigation has left it. */
    @Unique
    private @Nullable WalkRoute vanadium$route;

    @Shadow
    private void resetStuckTimeout() {
        throw new AssertionError();
    }

    @Override
    public void vanadium$follow(WalkRoute route) {
        this.vanadium$route = route;
        this.hasDelayedRecomputation = false;
        this.targetPos = route.path().getTarget();
        this.reachRange = 0;
        this.resetStuckTimeout();
    }

    @Inject(method = "stop", at = @At("HEAD"))
    private void vanadium$releaseRoute(CallbackInfo ci) {
        this.vanadium$route = null;
    }

    @Inject(method = "recomputePath", at = @At("HEAD"), cancellable = true)
    private void vanadium$noteChange(CallbackInfo ci) {
        if (this.vanadium$route != null && this.vanadium$route.noteChange(this.path)) {
            // Left set, it would hide all later changes from the route.
            this.hasDelayedRecomputation = false;
            ci.cancel();
        }
    }
}
