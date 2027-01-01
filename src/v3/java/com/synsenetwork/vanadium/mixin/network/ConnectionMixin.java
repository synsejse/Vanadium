package com.synsenetwork.vanadium.mixin.network;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.session.ConnectionAccess;
import com.synsenetwork.vanadium.session.ConnectionTransport;
import com.synsenetwork.vanadium.session.OutputLimits;
import com.synsenetwork.vanadium.session.PacketOutput;
import com.synsenetwork.vanadium.tracking.ObserverSession;
import com.synsenetwork.vanadium.tracking.StreamMarker;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import net.minecraft.network.Connection;
import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.DisconnectionDetails;
import net.minecraft.network.ProtocolInfo;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Gives a player's connection its {@link ObserverSession} for as long as it is in the play phase. What that one sends
 * and what vanilla sends only come into one order on the event loop, so it has its say there.
 *
 * <p>What the session writes skips vanilla's {@code send}, whose monitor the server thread can hold.
 */
@Mixin(Connection.class)
public abstract class ConnectionMixin implements ConnectionAccess {
    @Shadow
    private Channel channel;

    @Shadow
    private @Nullable DisconnectionDetails disconnectionDetails;

    @Shadow
    private int sentPackets;

    /** Null outside the play phase. Set by the server thread, read by the event loop. */
    @Unique
    private volatile @Nullable ObserverSession vanadium$observer;

    /** Packets of the session that vanilla's count, which is no atomic one, does not have yet. */
    @Unique
    private final AtomicInteger vanadium$uncounted = new AtomicInteger();

    @Shadow
    protected abstract void doSendPacket(Packet<?> packet, @Nullable ChannelFutureListener listener, boolean flush);

    @Override
    public @Nullable PacketOutput vanadium$output() {
        ObserverSession observer = this.vanadium$observer;
        return observer == null ? null : observer.output();
    }

    @Override
    public void vanadium$write(Packet<?> packet) {
        this.vanadium$uncounted.incrementAndGet();
        this.doSendPacket(packet, null, false);
    }

    @Override
    public void vanadium$setDisconnectionDetails(DisconnectionDetails details) {
        this.disconnectionDetails = details;
    }

    @Inject(method = "tickSecond", at = @At("HEAD"))
    private void vanadium$countWritten(CallbackInfo ci) {
        this.sentPackets += this.vanadium$uncounted.getAndSet(0);
    }

    @Inject(method = "setupOutboundProtocol", at = @At("HEAD"))
    private void vanadium$endObserver(ProtocolInfo<?> protocol, CallbackInfo ci) {
        ObserverSession observer = this.vanadium$observer;
        if (observer != null) {
            this.vanadium$observer = null;
            observer.close();
        }
    }

    @Inject(method = "setupOutboundProtocol", at = @At("TAIL"))
    private void vanadium$startObserver(ProtocolInfo<?> protocol, CallbackInfo ci) {
        if (protocol.id() == ConnectionProtocol.PLAY && protocol.flow() == PacketFlow.CLIENTBOUND) {
            this.vanadium$observer = new ObserverSession(ConnectionTransport.open((Connection) (Object) this,
                    this.channel, OutputLimits.DEFAULT));
        }
    }

    /** Always on the event loop, and nothing else is written between this and the write. */
    @WrapMethod(method = "doSendPacket")
    private void vanadium$replaceMarker(Packet<?> packet, @Nullable ChannelFutureListener listener, boolean flush,
            Operation<Void> original) {
        ObserverSession observer = this.vanadium$observer;
        Packet<?> written = packet;
        if (observer != null) {
            written = observer.atWrite(packet);
        } else if (packet instanceof StreamMarker) {
            written = null;
        }

        if (written != null) {
            original.call(written, listener, flush);
        }
    }
}
