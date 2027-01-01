package com.synsenetwork.vanadium.mixin.server.level;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.tracking.EntityMotion;
import com.synsenetwork.vanadium.tracking.EntityMotionAccess;
import com.synsenetwork.vanadium.tracking.RoundAccess;
import com.synsenetwork.vanadium.tracking.ServerEntityAccess;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundEntityPositionSyncPacket;
import net.minecraft.network.protocol.game.MovementPacket;
import net.minecraft.network.protocol.game.VecDeltaCodec;
import net.minecraft.server.level.ServerEntity;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.InterpolationTracker;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.PositionPath;
import net.minecraft.world.entity.UpdateInterval;
import net.minecraft.world.entity.vehicle.boat.AbstractBoat;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

/**
 * Tells an entity's {@link EntityMotion} who sees it, and keeps vanilla's moves back while turns publish them: a
 * relative one would count from a position that the client no longer has. Without the moves there is most often nothing
 * to send, which a few comparisons show.
 */
@Mixin(ServerEntity.class)
public abstract class ServerEntityMixin implements ServerEntityAccess, RoundAccess {
    /** Vanilla's limit in {@code sendChanges}, in blocks per tick squared: a smaller change of the velocity waits. */
    @Unique
    private static final double VANADIUM$VELOCITY_TOLERANCE_SQUARED = 1.0E-7;

    @Shadow
    @Final
    private Entity entity;

    @Shadow
    @Final
    private ServerEntity.Synchronizer synchronizer;

    @Shadow
    @Final
    private UpdateInterval updateInterval;

    @Shadow
    @Final
    private InterpolationTracker interpolationTracker;

    @Shadow
    @Final
    private VecDeltaCodec positionCodec;

    @Shadow
    private byte lastSentYRot;

    @Shadow
    private byte lastSentXRot;

    @Shadow
    private byte lastSentYHeadRot;

    @Shadow
    private Vec3 lastSentMovement;

    @Shadow
    private int tickCount;

    @Shadow
    private int teleportDelay;

    @Shadow
    private List<Entity> lastPassengers;

    @Shadow
    private boolean wasRiding;

    @Shadow
    private boolean wasOnGround;

    @Inject(method = "addPairing", at = @At("TAIL"))
    private void vanadium$addViewer(ServerPlayer player, CallbackInfo ci) {
        if (this.entity instanceof Mob || this.entity instanceof AbstractBoat) {
            EntityMotion.of(this.entity).addViewer(player.connection, this);
        }
    }

    @Inject(method = "removePairing", at = @At("HEAD"))
    private void vanadium$removeViewer(ServerPlayer player, CallbackInfo ci) {
        EntityMotion motion = ((EntityMotionAccess) this.entity).vanadium$motion();
        if (motion != null) {
            motion.removeViewer(player.connection);
        }
    }

    /**
     * Only the move is left out, and vanilla goes on with the metadata. What it would have sent is still noted, because
     * a client that begins to see the entity is given that position first.
     */
    @WrapMethod(method = "createMovePacket")
    private @Nullable MovementPacket<ClientGamePacketListener> vanadium$leaveOutPublishedMove(PositionPath position,
            byte yRot, byte xRot, boolean sendPosition, boolean sendRotation,
            Operation<@Nullable MovementPacket<ClientGamePacketListener>> original) {
        EntityMotion motion = ((EntityMotionAccess) this.entity).vanadium$motion();
        if (motion == null || !motion.isPublished()) {
            return original.call(position, yRot, xRot, sendPosition, sendRotation);
        }

        this.positionCodec.setBase(position.endPosition());
        this.lastSentYRot = yRot;
        this.lastSentXRot = xRot;
        return null;
    }

    /**
     * Everything that {@code sendChanges} looks at, except the position and the rotation. Nobody hears of a write to
     * the public fields among it, so each tick reads them. The interpolation tracker misses these ticks: its steps only
     * lead up to a move, and {@link #vanadium$resync} drops them.
     */
    @Override
    public boolean vanadium$passUnchanged() {
        EntityMotion motion = ((EntityMotionAccess) this.entity).vanadium$motion();
        if (motion == null || !motion.isPublished()) {
            return false;
        }

        // This is where a changed effect gets into the metadata.
        this.entity.updateDataBeforeSync();
        if (this.entity.needsSync || this.entity.syncPosition || this.entity.syncVelocity
                || this.entity.getEntityData().isDirty() || !this.entity.getPassengers().equals(this.lastPassengers)) {
            return false;
        }

        if (this.updateInterval.test(this.tickCount)) {
            if (this.vanadium$hasNewsForInterval()) {
                return false;
            }
            // As for a move that is left out of a visit.
            this.positionCodec.setBase(this.entity.trackingPosition());
            this.lastSentYRot = Mth.packDegrees(this.entity.getYRot());
            this.lastSentXRot = Mth.packDegrees(this.entity.getXRot());
        }
        this.tickCount++;
        return true;
    }

    /** What vanilla only looks at once per update interval, with its own tolerances. */
    @Unique
    private boolean vanadium$hasNewsForInterval() {
        // The first visit after a ride ends what vanilla remembers of it.
        if (this.entity.isPassenger() || this.wasRiding
                || Mth.packDegrees(this.entity.getYHeadRot()) != this.lastSentYHeadRot) {
            return true;
        }

        Vec3 movement = this.entity.getDeltaMovement();
        double difference = movement.distanceToSqr(this.lastSentMovement);
        return difference > VANADIUM$VELOCITY_TOLERANCE_SQUARED || difference > 0.0 && movement.lengthSqr() == 0.0
                || this.entity instanceof LivingEntity living
                        && !living.getAttributes().getAttributesToSync().isEmpty();
    }

    @Override
    public void vanadium$resync() {
        this.interpolationTracker.clear();
        this.positionCodec.setBase(this.entity.trackingPosition());
        this.lastSentYRot = Mth.packDegrees(this.entity.getYRot());
        this.lastSentXRot = Mth.packDegrees(this.entity.getXRot());
        this.wasOnGround = this.entity.onGround();
        this.teleportDelay = 0;
        this.synchronizer.sendToTrackingPlayers(ClientboundEntityPositionSyncPacket.of(this.entity));
    }
}
