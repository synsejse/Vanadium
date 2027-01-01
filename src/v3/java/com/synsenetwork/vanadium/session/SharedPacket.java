package com.synsenetwork.vanadium.session;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import net.fabricmc.fabric.api.networking.v1.context.PacketContext;
import net.fabricmc.fabric.api.networking.v1.context.PacketContextProvider;
import net.minecraft.network.PacketListener;
import net.minecraft.network.ProtocolInfo;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundAnimatePacket;
import net.minecraft.network.protocol.game.ClientboundBlockDestructionPacket;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundEntityEventPacket;
import net.minecraft.network.protocol.game.ClientboundEntityPositionSyncPacket;
import net.minecraft.network.protocol.game.ClientboundHurtAnimationPacket;
import net.minecraft.network.protocol.game.ClientboundLevelEventPacket;
import net.minecraft.network.protocol.game.ClientboundMoveEntityPacket;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.network.protocol.game.ClientboundRotateHeadPacket;
import net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.network.protocol.game.ClientboundSetPassengersPacket;
import net.minecraft.network.protocol.game.ClientboundSoundEntityPacket;
import net.minecraft.network.protocol.game.ClientboundSoundPacket;
import net.minecraft.network.protocol.game.ClientboundTakeItemEntityPacket;
import net.minecraft.network.protocol.game.ClientboundTeleportEntityPacket;
import org.jspecify.annotations.Nullable;

import java.util.Set;

/**
 * A packet of the play phase that several connections get, and its bytes once one of them needed them. Framing,
 * compression and encryption differ between connections and are not part of it. Only for packets of one server, whose
 * clients all have the same registries.
 *
 * @param <P> the packet, which is immutable
 */
public final class SharedPacket<P extends Packet<?>> {
    /** Room for a packet of a few fields without growing. */
    private static final int SMALL_PACKET_BYTES = 64;

    /** In place of the bytes of a packet that vanilla has to encode for each client. */
    private static final byte[] NOT_SHARED = {};

    /**
     * Vanilla's frequent broadcasts. They are immutable, none of them ends the protocol or gives the client another
     * level, and they are short enough not to be compressed as a rule.
     */
    private static final Set<Class<?>> BROADCASTS = Set.of(ClientboundSetEntityMotionPacket.class,
            ClientboundRotateHeadPacket.class, ClientboundMoveEntityPacket.Pos.class,
            ClientboundMoveEntityPacket.PosRot.class, ClientboundMoveEntityPacket.Rot.class,
            ClientboundEntityPositionSyncPacket.class, ClientboundTeleportEntityPacket.class,
            ClientboundSetEntityDataPacket.class, ClientboundRemoveEntitiesPacket.class,
            ClientboundEntityEventPacket.class, ClientboundAnimatePacket.class, ClientboundHurtAnimationPacket.class,
            ClientboundSetPassengersPacket.class, ClientboundTakeItemEntityPacket.class,
            ClientboundBlockUpdatePacket.class, ClientboundSectionBlocksUpdatePacket.class,
            ClientboundBlockDestructionPacket.class, ClientboundLevelEventPacket.class, ClientboundSoundPacket.class,
            ClientboundSoundEntityPacket.class);

    /** What a thread sent last: a broadcast sends the same packet to one connection after the other. */
    private static final ThreadLocal<@Nullable SharedPacket<?>> LAST_SENT = new ThreadLocal<>();

    /** Stands in for the client while a packet is encoded for all of them, and notes if a codec asks about it. */
    private static final class AnyClient implements PacketContext, PacketContextProvider {
        private boolean asked;

        @Override
        public PacketContext getPacketContext() {
            return this;
        }

        @Override
        public <T> @Nullable T get(ReadKey<T> key) {
            this.asked = true;
            return null;
        }

        @Override
        public <T> void set(Key<T> key, @Nullable T value) {
            this.asked = true;
        }
    }

    private final P packet;

    /** Null before the first use. Never changed afterwards, and garbage like the packet: nobody has to release it. */
    private volatile byte @Nullable [] body;

    public SharedPacket(P packet) {
        this.packet = packet;
    }

    /**
     * What a thread's calls in a row with the same packet have in common, or null for a packet that isn't one of
     * vanilla's frequent broadcasts. Any thread.
     */
    static @Nullable SharedPacket<?> ofSent(Packet<?> packet) {
        if (!BROADCASTS.contains(packet.getClass())) {
            return null;
        }

        SharedPacket<?> last = LAST_SENT.get();
        if (last == null || last.packet != packet) {
            last = new SharedPacket<>(packet);
            LAST_SENT.set(last);
        }
        return last;
    }

    public P packet() {
        return this.packet;
    }

    /**
     * What vanilla's encoder writes for the packet, its network id included. For reading only. Null if vanilla has to
     * encode it for each client: it fails, which vanilla's encoder reports to the connection, or a mod adapts it to
     * the client. Any event loop. Two that come first at the same time both encode it, as neither waits for the other.
     */
    byte @Nullable [] body(ProtocolInfo<?> protocol) {
        byte[] encoded = this.body;
        if (encoded == null) {
            encoded = this.encodeForAll(protocol);
            this.body = encoded;
        }
        return encoded == NOT_SHARED ? null : encoded;
    }

    private byte[] encodeForAll(ProtocolInfo<?> protocol) {
        AnyClient client = new AnyClient();
        ByteBuf output = Unpooled.buffer(SMALL_PACKET_BYTES);
        try {
            PacketContext.runWithContext(client, () -> encode(protocol, output, this.packet));
            return client.asked ? NOT_SHARED : ByteBufUtil.getBytes(output);
        } catch (RuntimeException _) {
            return NOT_SHARED;
        } finally {
            output.release();
        }
    }

    @SuppressWarnings("unchecked")
    private static <T extends PacketListener> void encode(ProtocolInfo<T> protocol, ByteBuf output, Packet<?> packet) {
        protocol.codec().encode(output, (Packet<? super T>) packet);
    }
}
