package com.synsenetwork.vanadium.mixin.world.entity;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.chunk.AsyncPortal;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.profiling.Profiler;
import net.minecraft.util.profiling.ProfilerFiller;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.PortalProcessor;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.NetherPortalBlock;
import net.minecraft.world.level.portal.TeleportTransition;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Coordinates asynchronous Nether portal searches on {@link Entity#handlePortal}. Keeps the entity in
 * the portal until the search and destination chunk preload finish, and cancels immediately if the
 * entity leaves the portal, changes dimension, or is removed.
 */
@Mixin(Entity.class)
public abstract class EntityPortalMixin {
    @Shadow
    @Nullable
    public PortalProcessor portalProcess;

    @Shadow
    public abstract Level level();

    @Shadow
    public abstract boolean isRemoved();

    @Shadow
    protected abstract void processPortalCooldown();

    @Shadow
    public abstract boolean canUsePortal(boolean allowVehicles);

    @Shadow
    public abstract void setPortalCooldown();

    @Shadow
    public abstract void teleportToPortalDestination(ServerLevel level, TeleportTransition transition);

    @Unique
    private AsyncPortal.@Nullable PendingSearch vanadium$portalSearch;

    @Inject(method = "setRemoved", at = @At("HEAD"))
    private void vanadium$cancelPortalSearchOnRemove(Entity.RemovalReason reason, CallbackInfo ci) {
        AsyncPortal.PendingSearch pending = this.vanadium$portalSearch;
        if (pending != null) {
            this.vanadium$portalSearch = null;
            pending.cancel("entity removed");
        }
    }

    @WrapMethod(method = "handlePortal")
    private void vanadium$handlePortalAsync(Operation<Void> original) {
        AsyncPortal.PendingSearch pending = this.vanadium$portalSearch;
        if (pending != null) {
            if (this.portalProcess != pending.processor
                    || !pending.processor.isInsidePortalThisTick()
                    || this.isRemoved()
                    || this.level() != pending.originLevel
                    || !this.canUsePortal(false)) {
                this.vanadium$portalSearch = null;
                pending.cancel("entity left portal");
                original.call();
                return;
            }
            this.processPortalCooldown();
            pending.processor.setAsInsidePortalThisTick(false);
            if (!pending.isDone()) return;
            this.vanadium$portalSearch = null;
            if (!pending.isCancelled()) {
                ProfilerFiller profiler = Profiler.get();
                profiler.push("portal");
                this.setPortalCooldown();
                TeleportTransition transition = AsyncPortal.resolveTransition(
                        pending, (ServerLevel) this.level(), (Entity) (Object) this);
                if (transition != null) {
                    this.teleportToPortalDestination((ServerLevel) this.level(), transition);
                }
                profiler.pop();
            }
            return;
        }
        if (!AsyncPortal.isEnabled()
                || !(this.level() instanceof ServerLevel level)
                || this.portalProcess == null
                || !(this.portalProcess.portal instanceof NetherPortalBlock)) {
            original.call();
            return;
        }
        this.processPortalCooldown();
        if (this.portalProcess.processPortalTeleportation(level, (Entity) (Object) this, this.canUsePortal(false))) {
            AsyncPortal.PendingSearch started = AsyncPortal.startSearch(level, (Entity) (Object) this, this.portalProcess);
            if (started != null) {
                this.vanadium$portalSearch = started;
                return;
            }
            ProfilerFiller profiler = Profiler.get();
            profiler.push("portal");
            this.setPortalCooldown();
            TeleportTransition transition = this.portalProcess.getPortalDestination(level, (Entity) (Object) this);
            if (transition != null) {
                this.teleportToPortalDestination(level, transition);
            }
            profiler.pop();
        } else if (this.portalProcess.hasExpired()) {
            this.portalProcess = null;
        }
    }
}
