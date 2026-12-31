package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.config.VanadiumConfig;
import com.synsenetwork.vanadium.network.ConnectionAccess;
import com.synsenetwork.vanadium.network.FrameEncoder;
import com.synsenetwork.vanadium.network.Outbox;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.embedded.EmbeddedChannel;
import net.fabricmc.fabric.api.networking.v1.context.PacketContext;
import net.minecraft.network.Connection;
import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.ProtocolInfo;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.BundlerInfo;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.common.ClientboundKeepAlivePacket;
import net.minecraft.network.protocol.common.custom.BrandPayload;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundMoveEntityPacket;
import net.minecraft.network.protocol.game.ClientboundStartConfigurationPacket;
import net.minecraft.network.protocol.game.GameProtocols;
import net.minecraft.network.protocol.game.VecDelta;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.UpdateInterval;
import net.minecraft.world.entity.animal.pig.Pig;
import org.jspecify.annotations.Nullable;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static com.synsenetwork.vanadium.live.Checks.check;

/** With and without batching, a connection puts the same bytes on the wire. */
final class OutboxChecks {
    /** The compression thresholds that are compared; -1 is a connection without compression. */
    private static final int[] THRESHOLDS = {-1, 64, 256};

    /** A mod's protocol: its codec asks for whom it writes, and writes the same as vanilla's here. */
    private record AdaptingProtocol(ProtocolInfo<ClientGamePacketListener> vanilla)
            implements ProtocolInfo<ClientGamePacketListener> {
        @Override
        public ConnectionProtocol id() {
            return this.vanilla.id();
        }

        @Override
        public PacketFlow flow() {
            return this.vanilla.flow();
        }

        @Override
        public StreamCodec<ByteBuf, Packet<? super ClientGamePacketListener>> codec() {
            return StreamCodec.of((buffer, packet) -> {
                PacketContext.orElseThrow().get(PacketContext.CONNECTION);
                this.vanilla.codec().encode(buffer, packet);
            }, this.vanilla.codec()::decode);
        }

        @Override
        public @Nullable BundlerInfo bundlerInfo() {
            return this.vanilla.bundlerInfo();
        }
    }

    private final ServerLevel level;

    private final Packet<?> small = new ClientboundMoveEntityPacket.Pos(7,
            new VecDelta.Linear((short) 5, (short) -3, (short) 900), true);

    /** The small packet, a large one and a bundle. */
    private final List<Packet<?>> packets;

    /** How often the listener of the packet that has one ran. */
    private int delivered;

    OutboxChecks(ServerLevel level) {
        this.level = level;
        this.packets = List.of(this.small,
                new ClientboundLevelChunkWithLightPacket(level.getChunk(0, 0), level.getLightEngine(), null, null),
                spawnBundle(level));
    }

    private static ClientboundBundlePacket spawnBundle(ServerLevel level) {
        Pig pig = new Pig(EntityTypes.PIG, level);
        pig.setPos(3, 70, -5);
        ServerPlayer viewer = Fixtures.player(level, "OutboxViewer");
        ChunkMap.TrackedEntity tracker = level.getChunkSource().chunkMap
                .new TrackedEntity(pig, 64, UpdateInterval.periodic(3), true);

        List<Packet<? super ClientGamePacketListener>> packets = new ArrayList<>();
        tracker.serverEntity.sendPairingData(viewer, packets::add);
        return new ClientboundBundlePacket(packets);
    }

    void run() {
        this.checkAdaptedPackets();
        VanadiumConfig config = Vanadium.config();
        boolean previous = config.batchPackets;
        try {
            for (int threshold : THRESHOLDS) {
                config.batchPackets = false;
                byte[] expected = this.wire(threshold);
                config.batchPackets = true;
                byte[] batched = this.wire(threshold);
                check(Arrays.equals(batched, expected), "threshold " + threshold + ": " + batched.length
                        + " batched bytes differ from " + expected.length + " at "
                        + Arrays.mismatch(batched, expected));
                System.out.println("OUTBOX_PARITY_PASSED threshold=" + threshold + " bytes=" + expected.length);
            }
        } finally {
            config.batchPackets = previous;
        }
    }

    /** A mod's codec may write something else for each receiver: such a packet is not encoded once for all of them. */
    private void checkAdaptedPackets() {
        ProtocolInfo<ClientGamePacketListener> protocol = this.protocol();
        ProtocolInfo<ClientGamePacketListener> adapting = new AdaptingProtocol(protocol);
        FrameEncoder encoder = FrameEncoder.get();
        ByteBuf frames = Unpooled.buffer();
        List<Boolean> encoded = encoder.forEverybody(() -> List.of(
                encoder.encode(this.small, protocol, 256, frames),
                encoder.encode(this.small, adapting, 256, frames),
                encoder.encode(this.small, protocol, 256, frames)));
        check(encoded.equals(List.of(true, false, true)), "encoded for everybody: " + encoded);

        ByteBuf twice = Unpooled.buffer();
        for (int i = 0; i < 2; i++) {
            encoder.encode(this.small, protocol, 256, twice);
        }
        check(frames.equals(twice), "a packet for one receiver was left among those for everybody");
    }

    private ProtocolInfo<ClientGamePacketListener> protocol() {
        return GameProtocols.CLIENTBOUND_TEMPLATE.bind(
                RegistryFriendlyByteBuf.decorator(this.level.registryAccess()));
    }

    /** What a connection with this compression threshold puts on the wire until it leaves the play protocol. */
    private byte[] wire(int threshold) {
        ProtocolInfo<ClientGamePacketListener> protocol = this.protocol();
        Connection connection = new Connection(PacketFlow.SERVERBOUND);
        EmbeddedChannel channel = new EmbeddedChannel(new ChannelInitializer<>() {
            @Override
            protected void initChannel(Channel channel) {
                Connection.configureSerialization(channel.pipeline(), PacketFlow.SERVERBOUND, false, null);
                connection.configurePacketHandler(channel.pipeline());
            }
        });
        connection.setupCompression(threshold, true);
        connection.setupOutboundProtocol(protocol);
        Outbox outbox = ((ConnectionAccess) connection).vanadium$outbox();
        check(outbox != null, "a play connection without an outbox");
        this.delivered = 0;

        for (Packet<?> packet : this.packets) {
            connection.send(packet, null, false);
        }
        connection.flushChannel();
        // The same packet again and again, as in a broadcast.
        for (Packet<?> packet : this.packets) {
            for (int i = 0; i < 3; i++) {
                connection.send(packet, null, false);
            }
        }
        connection.send(new ClientboundCustomPayloadPacket(new BrandPayload("vanadium")), null, false);
        connection.send(new ClientboundKeepAlivePacket(7), _ -> this.delivered++, false);
        connection.send(this.small, null, true);

        // Frames made elsewhere, for this threshold and for others.
        for (int made : new int[]{threshold, 128, -1}) {
            ByteBuf frames = Unpooled.buffer();
            for (Packet<?> packet : this.packets) {
                check(FrameEncoder.get().encode(packet, protocol, made, frames), "could not encode " + packet);
            }
            outbox.sendFrames(frames, made);
            connection.send(this.small, null, false);
        }
        connection.flushChannel();
        check(this.delivered == 1, "the listener ran " + this.delivered + " times");

        connection.send(this.small, null, false);
        connection.send(ClientboundStartConfigurationPacket.INSTANCE, null, true);
        check(channel.pipeline().get("outbound_config") != null, "the terminal packet did not end the protocol");
        byte[] bytes = written(channel);
        channel.finishAndReleaseAll();
        return bytes;
    }

    private static byte[] written(EmbeddedChannel channel) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        for (ByteBuf buffer = channel.readOutbound(); buffer != null; buffer = channel.readOutbound()) {
            bytes.writeBytes(ByteBufUtil.getBytes(buffer));
            buffer.release();
        }
        return bytes.toByteArray();
    }
}
