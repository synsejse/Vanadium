package com.synsenetwork.vanadium.mixin.network;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.synsenetwork.vanadium.session.ConnectionAccess;
import com.synsenetwork.vanadium.session.ConnectionTransport;
import com.synsenetwork.vanadium.session.OutputLimits;
import com.synsenetwork.vanadium.session.PacketOutput;
import com.synsenetwork.vanadium.session.PacketStream;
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
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Queue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Gives a player's connection its {@link ObserverSession} and its {@link PacketStream} for as long as it is in the
 * play phase. What the session sends and what vanilla sends come into one order in the stream. It is written on the
 * event loop, where the session has its say. Vanilla would queue a task there for each packet.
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

    @Shadow
    @Final
    private Queue<Consumer<Connection>> pendingActions;

    /** Null outside the play phase. Set by the server thread. */
    @Unique
    private volatile @Nullable PacketStream vanadium$stream;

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
        this.vanadium$writeSent(packet, null);
    }

    @Override
    public void vanadium$writeSent(Packet<?> packet, @Nullable ChannelFutureListener listener) {
        this.doSendPacket(packet, listener, false);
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

        PacketStream stream = this.vanadium$stream;
        if (stream != null) {
            this.vanadium$stream = null;
            stream.end();
        }
    }

    @Inject(method = "setupOutboundProtocol", at = @At("TAIL"))
    private void vanadium$startObserver(ProtocolInfo<?> protocol, CallbackInfo ci) {
        if (protocol.id() == ConnectionProtocol.PLAY && protocol.flow() == PacketFlow.CLIENTBOUND) {
            Connection connection = (Connection) (Object) this;
            PacketStream stream = new PacketStream(connection, this.channel);
            this.vanadium$observer = new ObserverSession(ConnectionTransport.open(connection, this.channel, stream,
                    OutputLimits.DEFAULT));
            this.vanadium$stream = stream;
        }
    }

    /** After the packet is counted and Fabric was told, in place of a task of its own. */
    @Inject(method = "sendPacket", at = @At(value = "INVOKE", ordinal = 0,
            target = "Lio/netty/channel/Channel;eventLoop()Lio/netty/channel/EventLoop;", remap = false),
            cancellable = true)
    private void vanadium$sendInStream(Packet<?> packet, @Nullable ChannelFutureListener listener, boolean flush,
            CallbackInfo ci) {
        PacketStream stream = this.vanadium$stream;
        if (stream == null) {
            return;
        }
        if (this.channel.eventLoop().inEventLoop()) {
            stream.beforeDirect(packet);
            return;
        }

        stream.send(packet, listener, flush);
        ci.cancel();
    }

    @Inject(method = "flush", at = @At("HEAD"), cancellable = true)
    private void vanadium$flushStream(CallbackInfo ci) {
        PacketStream stream = this.vanadium$stream;
        if (stream != null) {
            stream.flush();
            ci.cancel();
        }
    }

    /** Vanilla asks the channel itself, which doesn't know yet what is in the stream. */
    @WrapOperation(method = "tick", at = @At(value = "INVOKE",
            target = "Lio/netty/channel/Channel;flush()Lio/netty/channel/Channel;", remap = false))
    private Channel vanadium$flushStreamInTick(Channel channel, Operation<Channel> original) {
        PacketStream stream = this.vanadium$stream;
        if (stream == null) {
            return original.call(channel);
        }

        stream.flush();
        return channel;
    }

    /** Spares each packet vanilla's monitor. Actions only wait for a channel that isn't open. */
    @Inject(method = "flushQueue", at = @At("HEAD"), cancellable = true)
    private void vanadium$skipEmptyQueue(CallbackInfo ci) {
        if (this.vanadium$stream != null && this.pendingActions.isEmpty()) {
            ci.cancel();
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
