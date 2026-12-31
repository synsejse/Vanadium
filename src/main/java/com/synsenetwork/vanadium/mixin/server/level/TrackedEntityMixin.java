package com.synsenetwork.vanadium.mixin.server.level;

import com.synsenetwork.vanadium.tracking.TrackedEntityAccess;
import com.synsenetwork.vanadium.tracking.TrackedState;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Has {@link TrackedState} decide what the players who see an entity are sent of it. */
@Mixin(ChunkMap.TrackedEntity.class)
public abstract class TrackedEntityMixin implements TrackedEntityAccess {
    @Shadow
    @Final
    Entity entity;

    @Unique
    private TrackedState vanadium$trackedState;

    @Override
    public TrackedState vanadium$trackedState() {
        return this.vanadium$trackedState;
    }

    @Inject(method = "<init>", at = @At("RETURN"))
    private void vanadium$init(CallbackInfo ci) {
        this.vanadium$trackedState = new TrackedState((ChunkMap.TrackedEntity) (Object) this,
                (ServerLevel) this.entity.level());
    }

    @Inject(method = "sendToTrackingPlayers", at = @At("HEAD"), cancellable = true)
    private void vanadium$capture(Packet<? super ClientGamePacketListener> packet, CallbackInfo ci) {
        if (this.vanadium$trackedState.capture(packet)) {
            ci.cancel();
        }
    }
}
