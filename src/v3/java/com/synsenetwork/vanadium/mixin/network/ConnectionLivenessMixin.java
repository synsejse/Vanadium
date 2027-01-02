package com.synsenetwork.vanadium.mixin.network;

import com.synsenetwork.vanadium.session.LivenessAccess;
import com.synsenetwork.vanadium.session.PlayLiveness;
import io.netty.channel.Channel;
import net.minecraft.network.Connection;
import net.minecraft.network.PacketListener;
import net.minecraft.network.ProtocolInfo;
import org.jspecify.annotations.Nullable;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Starts and ends a {@link PlayLiveness} with the listener that it belongs to. Vanilla only stops to tick a listener
 * that is replaced, and a timer would go on.
 */
@Mixin(Connection.class)
public abstract class ConnectionLivenessMixin {
    @Shadow
    private Channel channel;

    @Shadow
    private volatile @Nullable PacketListener packetListener;

    /** Once vanilla has checked the new listener, and before the event loop can hand it a packet. */
    @Inject(method = "setupInboundProtocol", at = @At(value = "FIELD", opcode = Opcodes.PUTFIELD,
            target = "Lnet/minecraft/network/Connection;packetListener:Lnet/minecraft/network/PacketListener;"))
    private void vanadium$changeLiveness(ProtocolInfo<?> protocol, PacketListener next, CallbackInfo ci) {
        if (this.packetListener instanceof LivenessAccess access) {
            PlayLiveness liveness = access.vanadium$liveness();
            if (liveness != null) {
                liveness.end();
            }
        }
        if (next instanceof LivenessAccess access) {
            access.vanadium$startLiveness(this.channel);
        }
    }
}
