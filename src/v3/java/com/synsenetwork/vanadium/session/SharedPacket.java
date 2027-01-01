package com.synsenetwork.vanadium.session;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import net.minecraft.network.PacketListener;
import net.minecraft.network.ProtocolInfo;
import net.minecraft.network.protocol.Packet;
import org.jspecify.annotations.Nullable;

/**
 * A packet of the play phase that several connections get, and its bytes once one of them needed them. Framing,
 * compression and encryption differ between connections and are not part of it. Only for packets that are encoded
 * without the registries and look the same to every client.
 *
 * @param <P> the packet, which is immutable
 */
public final class SharedPacket<P extends Packet<?>> {
    /** Room for a packet of a few fields without growing. */
    private static final int SMALL_PACKET_BYTES = 64;

    private final P packet;

    /** Null before the first use. Never changed afterwards, and garbage like the packet: nobody has to release it. */
    private volatile byte @Nullable [] body;

    public SharedPacket(P packet) {
        this.packet = packet;
    }

    public P packet() {
        return this.packet;
    }

    /**
     * What vanilla's encoder writes for the packet, its network id included. For reading only. Any event loop. Two
     * that come first at the same time both encode it, as neither waits for the other.
     */
    byte[] body(ProtocolInfo<?> protocol) {
        byte[] encoded = this.body;
        if (encoded == null) {
            ByteBuf output = Unpooled.buffer(SMALL_PACKET_BYTES);
            try {
                encode(protocol, output, this.packet);
                encoded = ByteBufUtil.getBytes(output);
            } finally {
                output.release();
            }
            this.body = encoded;
        }
        return encoded;
    }

    @SuppressWarnings("unchecked")
    private static <T extends PacketListener> void encode(ProtocolInfo<T> protocol, ByteBuf output, Packet<?> packet) {
        protocol.codec().encode(output, (Packet<? super T>) packet);
    }
}
