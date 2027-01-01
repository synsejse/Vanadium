package com.synsenetwork.vanadium.mixin.network;

import com.synsenetwork.vanadium.session.MotionOutputAccess;
import net.minecraft.network.Connection;
import net.minecraft.network.ProtocolInfo;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Motion and other broadcasts are written as frames that go past vanilla's encoder. Whoever makes them needs its
 * protocol, which vanilla hands on and forgets, and vanilla's count of sent packets has to include the motion.
 */
@Mixin(Connection.class)
public abstract class ConnectionMotionOutputMixin implements MotionOutputAccess {
    @Shadow
    private int sentPackets;

    /** Set by the server thread. */
    @Unique
    private volatile @Nullable ProtocolInfo<?> vanadium$outboundProtocol;

    /** Frames that vanilla's count, which is no atomic one, does not have yet. */
    @Unique
    private final AtomicInteger vanadium$uncountedFrames = new AtomicInteger();

    @Override
    public @Nullable ProtocolInfo<?> vanadium$outboundProtocol() {
        return this.vanadium$outboundProtocol;
    }

    @Override
    public void vanadium$countFrame() {
        this.vanadium$uncountedFrames.incrementAndGet();
    }

    @Inject(method = "tickSecond", at = @At("HEAD"))
    private void vanadium$countFrames(CallbackInfo ci) {
        this.sentPackets += this.vanadium$uncountedFrames.getAndSet(0);
    }

    /** At the head, because {@link ConnectionMixin} opens the output at the tail. */
    @Inject(method = "setupOutboundProtocol", at = @At("HEAD"))
    private void vanadium$keepOutboundProtocol(ProtocolInfo<?> protocol, CallbackInfo ci) {
        this.vanadium$outboundProtocol = protocol;
    }
}
