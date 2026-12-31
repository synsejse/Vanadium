package com.synsenetwork.vanadium.mixin.network;

import com.synsenetwork.vanadium.network.ConnectionAccess;
import com.synsenetwork.vanadium.network.Outbox;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import net.minecraft.network.Connection;
import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.ProtocolInfo;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * <b>Outbox</b>: what a connection sends in the play protocol goes through its {@link Outbox}. Other protocols keep
 * vanilla's path; both protocol switches wait for the pipeline, so nothing of one protocol overtakes the other.
 *
 * <p><b>Non-blocking disconnect</b> (from VMP, MIT, Copyright (c) ishland): vanilla waits for the channel to close only
 * so that isOpen() reads false afterwards. A disconnect can come from a worker in a wave, where a wait stalls the
 * whole wave, so a flag folded into every isOpen() check of this class stands in for it.
 */
@Mixin(Connection.class)
public abstract class ConnectionMixin implements ConnectionAccess {
    @Shadow
    private Channel channel;

    @Unique
    private volatile boolean vanadium$closing = false;

    @Unique
    @Nullable
    private volatile Outbox vanadium$outbox;

    @Override
    @Nullable
    public Outbox vanadium$outbox() {
        return this.vanadium$outbox;
    }

    @Inject(method = "setupOutboundProtocol", at = @At("HEAD"))
    private void vanadium$finishOutbox(ProtocolInfo<?> protocol, CallbackInfo ci) {
        Outbox outbox = this.vanadium$outbox;
        if (outbox == null) {
            return;
        }

        this.vanadium$outbox = null;
        outbox.flush();
    }

    @Inject(method = "setupOutboundProtocol", at = @At("TAIL"))
    private void vanadium$startOutbox(ProtocolInfo<?> protocol, CallbackInfo ci) {
        if (protocol.id() == ConnectionProtocol.PLAY && protocol.flow() == PacketFlow.CLIENTBOUND) {
            this.vanadium$outbox = new Outbox((Connection) (Object) this, this.channel, protocol);
        }
    }

    /** After the packet count and Fabric's callback, in place of the packet's own event-loop task. */
    @Inject(method = "sendPacket", at = @At(value = "INVOKE", ordinal = 0,
            target = "Lio/netty/channel/Channel;eventLoop()Lio/netty/channel/EventLoop;", remap = false),
            cancellable = true)
    private void vanadium$sendThroughOutbox(Packet<?> packet, @Nullable ChannelFutureListener listener, boolean flush,
                                            CallbackInfo ci) {
        Outbox outbox = this.vanadium$outbox;
        if (outbox == null) {
            return;
        }

        outbox.send(packet, listener);
        if (flush) {
            outbox.flushSoon();
        }
        ci.cancel();
    }

    @Inject(method = "flush", at = @At("HEAD"), cancellable = true)
    private void vanadium$flushOutbox(CallbackInfo ci) {
        Outbox outbox = this.vanadium$outbox;
        if (outbox == null) {
            return;
        }

        outbox.flushSoon();
        ci.cancel();
    }

    /** An outbox flushes everything it writes, so vanilla's extra flush in the middle of the tick has nothing to do. */
    @Redirect(method = "tick", at = @At(value = "INVOKE",
            target = "Lio/netty/channel/Channel;flush()Lio/netty/channel/Channel;", remap = false))
    private Channel vanadium$skipMidTickFlush(Channel instance) {
        return this.vanadium$outbox == null ? instance.flush() : instance;
    }

    @Redirect(method = "disconnect(Lnet/minecraft/network/DisconnectionDetails;)V", at = @At(value = "INVOKE",
            target = "Lio/netty/channel/ChannelFuture;awaitUninterruptibly()Lio/netty/channel/ChannelFuture;",
            remap = false))
    private ChannelFuture vanadium$dontBlockOnClose(ChannelFuture instance) {
        this.vanadium$closing = true;
        return instance;
    }

    @Redirect(method = "*", at = @At(value = "INVOKE",
            target = "Lio/netty/channel/Channel;isOpen()Z", remap = false))
    private boolean vanadium$isOpenAndNotClosing(Channel instance) {
        return this.channel != null && this.channel.isOpen() && !this.vanadium$closing;
    }
}
