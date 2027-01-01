package com.synsenetwork.vanadium.mixin.world.entity;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.chunk.ArrivalSearches;
import com.synsenetwork.vanadium.chunk.PortalTravelAccess;
import com.synsenetwork.vanadium.tick.CurrentWave;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.PortalProcessor;
import net.minecraft.world.entity.item.FallingBlockEntity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.EndPortalBlock;
import net.minecraft.world.level.block.Portal;
import net.minecraft.world.level.portal.TeleportTransition;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** An entity leaves through a portal after the entity wave, once the other side is loaded ({@link ArrivalSearches}). */
@Mixin(Entity.class)
public abstract class EntityPortalMixin implements PortalTravelAccess {
    @Shadow
    private int portalCooldown;

    @Unique
    private boolean vanadium$travelling;

    /** Where the traveller waits. Unknown when it leaves at once, in the middle of its tick. */
    @Unique
    private @Nullable Vec3 vanadium$departure;

    @Shadow
    public abstract Level level();

    @Shadow
    public abstract boolean isRemoved();

    @Shadow
    public abstract Entity.@Nullable RemovalReason getRemovalReason();

    @Shadow
    protected abstract void unsetRemoved();

    @Shadow
    public abstract Vec3 position();

    @Shadow
    public abstract Entity getRootVehicle();

    @Shadow
    public abstract void setPortalCooldown();

    @Shadow
    public abstract void teleportToPortalDestination(ServerLevel level, TeleportTransition transition);

    @Override
    public boolean vanadium$isTravelling() {
        return this.vanadium$travelling;
    }

    @Override
    public void vanadium$waitHere() {
        this.vanadium$departure = this.position();
    }

    /** They still stand in the portal for the rest of that tick, and it must not send them back when they arrive. */
    @Inject(method = "setAsInsidePortal", at = @At("HEAD"), cancellable = true)
    private void vanadium$enterOnce(Portal portal, BlockPos pos, CallbackInfo ci) {
        if (this.vanadium$travelling) {
            ci.cancel();
        }
    }

    /** Who rides along stands still as well. */
    @ModifyReturnValue(method = "isInvulnerableToBase", at = @At("RETURN"))
    private boolean vanadium$protectTraveller(boolean invulnerable) {
        return invulnerable || ((PortalTravelAccess) this.getRootVehicle()).vanadium$isTravelling();
    }

    /** Who has to wait in the portal first finds the other side loaded when they leave. */
    @WrapOperation(method = "handlePortal", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/PortalProcessor;processPortalTeleportation("
                    + "Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/Entity;Z)Z"))
    private boolean vanadium$prepareJourney(PortalProcessor process, ServerLevel level, Entity self, boolean allowed,
                                            Operation<Boolean> original) {
        boolean enters = allowed && process.isInsidePortalThisTick() && process.getPortalTime() == 0;
        boolean leaves = original.call(process, level, self, allowed);
        VanadiumServer vanadium = VanadiumServer.instance();
        if (enters && !leaves && vanadium != null) {
            CurrentWave.runAfterParallelWave(() -> vanadium.arrivals().prepare(
                    () -> process.getPortalDestination(level, self)));
        }
        return leaves;
    }

    /**
     * The search for the destination and the teleport change other levels, which are ticking in the same wave. The
     * portal's cooldown begins with the arrival: a traveller who is saved while they wait must still travel when they
     * are loaded again.
     */
    @WrapOperation(method = "handlePortal", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/PortalProcessor;"
                    + "getPortalDestination(Lnet/minecraft/server/level/ServerLevel;"
                    + "Lnet/minecraft/world/entity/Entity;)Lnet/minecraft/world/level/portal/TeleportTransition;"))
    private @Nullable TeleportTransition vanadium$depart(PortalProcessor process, ServerLevel level, Entity self,
                                                         Operation<@Nullable TeleportTransition> original) {
        VanadiumServer vanadium = VanadiumServer.instance();
        if (vanadium == null) {
            return original.call(process, level, self);
        }

        this.vanadium$travelling = true;
        this.vanadium$departure = null;
        this.portalCooldown = 0;
        CurrentWave.runAfterParallelWave(() -> vanadium.arrivals().search(() -> {
            if (!this.vanadium$canLeave(level, process)) {
                return null;
            }

            // An ender pearl keeps its chunk loaded only while it ticks.
            level.getChunkSource().addTicketWithRadius(TicketType.PORTAL, self.chunkPosition(), 0);
            return original.call(process, level, self);
        }, transition -> {
            this.vanadium$travelling = false;
            if (!this.vanadium$canLeave(level, process)) {
                return;
            }

            this.setPortalCooldown();
            if (transition == null) {
                return;
            }
            if (this.isRemoved()) {
                this.unsetRemoved();
            }
            this.teleportToPortalDestination(level, transition);
        }, failure -> {
            this.vanadium$travelling = false;
            this.setPortalCooldown();
            Vanadium.LOGGER.error("{} cannot leave through the portal at {}", self, process.getEntryPosition(),
                    failure);
        }));
        return null;
    }

    /**
     * Not once somebody has moved them away: where they arrive depends on where they are. Vanilla lets a falling block
     * that lands inside an End portal travel as well, on purpose: it becomes two.
     */
    @Unique
    private boolean vanadium$canLeave(ServerLevel level, PortalProcessor process) {
        if (this.level() != level) {
            return false;
        }
        if (this.vanadium$departure != null && !this.position().equals(this.vanadium$departure)) {
            return false;
        }
        return !this.isRemoved() || this.getRemovalReason() == Entity.RemovalReason.DISCARDED
                && process.portal instanceof EndPortalBlock && (Object) this instanceof FallingBlockEntity;
    }
}
