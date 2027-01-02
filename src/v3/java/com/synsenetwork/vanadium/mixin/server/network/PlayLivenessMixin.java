package com.synsenetwork.vanadium.mixin.server.network;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.synsenetwork.vanadium.session.ConnectionAccess;
import com.synsenetwork.vanadium.session.LivenessAccess;
import com.synsenetwork.vanadium.session.PlayLiveness;
import io.netty.channel.Channel;
import net.minecraft.network.Connection;
import net.minecraft.network.DisconnectionDetails;
import net.minecraft.network.protocol.common.ServerboundKeepAlivePacket;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import org.jspecify.annotations.Nullable;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Leaves the pings of a player in the game to {@link PlayLiveness}. Vanilla sends them in the server's tick, and has
 * the event loop wait for the server thread after a wrong answer. The configuration, the owner of a single-player world
 * and connections without an output of ours stay with vanilla.
 */
@Mixin(ServerCommonPacketListenerImpl.class)
public abstract class PlayLivenessMixin implements LivenessAccess {
    @Shadow
    @Final
    public Connection connection;

    /** Initial value from the preceding phase. */
    @Shadow
    private int latency;

    /** Stays after its end, as vanilla's own pings must not take over then. */
    @Unique
    private volatile @Nullable PlayLiveness vanadium$liveness;

    @Shadow
    protected abstract boolean isSingleplayerOwner();

    @Override
    public @Nullable PlayLiveness vanadium$liveness() {
        return this.vanadium$liveness;
    }

    @Override
    public void vanadium$startLiveness(Channel channel) {
        if ((Object) this instanceof ServerGamePacketListenerImpl && !this.isSingleplayerOwner()
                && ((ConnectionAccess) this.connection).vanadium$output() != null) {
            this.vanadium$liveness = PlayLiveness.start(this.connection, channel, this.latency);
        }
    }

    /** The player list and the next phase both use the value published by the event loop. */
    @ModifyExpressionValue(method = {"latency", "createCookie"}, require = 2,
            at = @At(value = "FIELD", opcode = Opcodes.GETFIELD,
                    target = "Lnet/minecraft/server/network/ServerCommonPacketListenerImpl;latency:I"))
    private int vanadium$measuredLatency(int initial) {
        PlayLiveness liveness = this.vanadium$liveness;
        return liveness == null ? initial : liveness.latency();
    }

    @Inject(method = "keepConnectionAlive", at = @At("HEAD"), cancellable = true)
    private void vanadium$skipPing(CallbackInfo ci) {
        if (this.vanadium$liveness != null) {
            ci.cancel();
        }
    }

    /** On the event loop. */
    @Inject(method = "handleKeepAlive", at = @At("HEAD"), cancellable = true)
    private void vanadium$takeAnswer(ServerboundKeepAlivePacket packet, CallbackInfo ci) {
        PlayLiveness liveness = this.vanadium$liveness;
        if (liveness != null) {
            liveness.answer(packet.getId());
            ci.cancel();
        }
    }

    /** Vanilla calls this before it sends the packet that ends the phase. */
    @Inject(method = "close", at = @At("HEAD"))
    private void vanadium$closeLiveness(CallbackInfo ci) {
        PlayLiveness liveness = this.vanadium$liveness;
        if (liveness != null) {
            liveness.closeListener();
        }
    }

    /** From here on vanilla doesn't read answers any more, so their absence would count as a timeout. */
    @Inject(method = "disconnect(Lnet/minecraft/network/DisconnectionDetails;)V", at = @At("HEAD"))
    private void vanadium$endLiveness(DisconnectionDetails details, CallbackInfo ci) {
        PlayLiveness liveness = this.vanadium$liveness;
        if (liveness != null) {
            liveness.end();
        }
    }
}
