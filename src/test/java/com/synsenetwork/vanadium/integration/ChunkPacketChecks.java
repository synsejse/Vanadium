package com.synsenetwork.vanadium.integration;

import com.mojang.authlib.GameProfile;
import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.chunk.ChunkPacketPreparation;
import com.synsenetwork.vanadium.config.VanadiumConfig;
import com.synsenetwork.vanadium.live.LiveServer;
import com.synsenetwork.vanadium.tick.TickScheduler;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import net.minecraft.core.BlockPos;
import net.minecraft.network.Connection;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.game.ClientboundChunkBatchFinishedPacket;
import net.minecraft.network.protocol.game.ClientboundChunkBatchStartPacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.PlayerChunkSender;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.LevelChunk;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

import static com.synsenetwork.vanadium.live.Checks.check;

/** Chunk packets whose sections were prepared are the ones vanilla makes, sent by the same thread in the same batch. */
final class ChunkPacketChecks {
    private static final int CHUNKS = 8;

    private final ServerLevel level;
    private final TickScheduler scheduler = LiveServer.vanadium().scheduler();
    private final Thread caller = Thread.currentThread();

    /** By their x coordinate; one has a chest. */
    private final List<LevelChunk> chunks = new ArrayList<>();

    /** What vanilla sends of each. */
    private final List<byte[]> reference = new ArrayList<>();
    private final GameProfile profile = new GameProfile(UUID.randomUUID(), "PacketChecks");
    private final ServerPlayer player;
    private final List<Packet<?>> packets = new ArrayList<>();

    ChunkPacketChecks(ServerLevel level) {
        this.level = level;
        this.player = new ServerPlayer(level.getServer(), level, this.profile, ClientInformation.createDefault());
    }

    void run() {
        try {
            for (int x = 0; x < CHUNKS; x++) {
                this.level.setChunkForced(x, 0, true);
                this.chunks.add(this.level.getChunk(x, 0));
            }
            this.level.setBlockAndUpdate(new BlockPos(0, 100, 0), Blocks.CHEST.defaultBlockState());
            for (LevelChunk chunk : this.chunks) {
                this.reference.add(this.bytes(new ClientboundLevelChunkPacketData(chunk)));
            }
            this.checkPreparation();
            this.checkDisabled();
            Fixtures.awaitChunks(this.level, this::areSendable, () -> "fixture chunks not ready for sending");
            this.checkSending();
            this.checkFailingSend();
            System.out.println("CHUNK_PACKET_CHECKS_PASSED chunks=" + CHUNKS + " blockEntity=chest");
        } finally {
            for (int x = 0; x < CHUNKS; x++) {
                this.level.setChunkForced(x, 0, false);
            }
        }
    }

    private byte[] bytes(ClientboundLevelChunkPacketData data) {
        RegistryFriendlyByteBuf buffer = new RegistryFriendlyByteBuf(Unpooled.buffer(), this.level.registryAccess());
        try {
            ClientboundLevelChunkPacketData.STREAM_CODEC.encode(buffer, data);
            return ByteBufUtil.getBytes(buffer);
        } finally {
            buffer.release();
        }
    }

    private void checkPreparation() {
        try (ChunkPacketPreparation batch = new ChunkPacketPreparation()) {
            batch.prepare(this.scheduler, this.chunks);
            for (int i = 0; i < CHUNKS; i++) {
                LevelChunk chunk = this.chunks.get(i);
                check(batch.payload(chunk) != null, "missing prepared section data");
                check(Arrays.equals(this.reference.get(i), this.bytes(new ClientboundLevelChunkPacketData(chunk))),
                        "prepared packet differs from vanilla");
            }
        }
        check(ChunkPacketPreparation.current() == null, "packet scope retained chunks");
    }

    private void checkDisabled() {
        VanadiumConfig config = Vanadium.config();
        boolean previous = config.parallelChunkPackets;
        try (ChunkPacketPreparation batch = new ChunkPacketPreparation()) {
            config.parallelChunkPackets = false;
            batch.prepare(this.scheduler, this.chunks);
            check(batch.payload(this.chunks.getFirst()) == null, "disabled packet preparation ran");
        } finally {
            config.parallelChunkPackets = previous;
        }
    }

    private boolean areSendable() {
        ChunkMap map = this.level.getChunkSource().chunkMap;
        return this.chunks.stream().allMatch(chunk -> map.getChunkToSend(chunk.getPos().pack()) != null);
    }

    private void checkSending() {
        this.player.connection = this.connection(this::receive);
        this.player.setPos(0, 100, 0);
        PlayerChunkSender sender = this.sender();
        sender.sendNextChunks(this.player);
        check(this.packets.getFirst() instanceof ClientboundChunkBatchStartPacket, "missing batch start");
        check(this.packets.getLast() instanceof ClientboundChunkBatchFinishedPacket, "missing batch finish");
        check(this.packets.stream().filter(ClientboundLevelChunkWithLightPacket.class::isInstance).count() == CHUNKS,
                "wrong packet batch size");
        check(ChunkPacketPreparation.current() == null, "sender leaked prepared buffers");

        int sent = this.packets.size();
        sender.sendNextChunks(this.player);
        check(this.packets.size() == sent, "sender ignored batch acknowledgment limit");
    }

    private ServerGamePacketListenerImpl connection(Consumer<Packet<?>> onSend) {
        return new ServerGamePacketListenerImpl(this.level.getServer(), new Connection(PacketFlow.SERVERBOUND),
                this.player, CommonListenerCookie.createInitial(this.profile, false)) {
            @Override
            public void send(Packet<?> packet) {
                onSend.accept(packet);
            }
        };
    }

    private void receive(Packet<?> packet) {
        check(Thread.currentThread() == this.caller, "packet send moved off the caller");
        if (packet instanceof ClientboundLevelChunkWithLightPacket sent) {
            ChunkPacketPreparation batch = ChunkPacketPreparation.current();
            check(batch != null && batch.payload(this.chunks.get(sent.x())) != null, "sender did not prepare packets");
            check(Arrays.equals(this.reference.get(sent.x()), this.bytes(sent.chunkData())),
                    "sender changed chunk data");
        }
        this.packets.add(packet);
    }

    /** With all of the chunks still to send. */
    private PlayerChunkSender sender() {
        PlayerChunkSender sender = new PlayerChunkSender(false);
        for (LevelChunk chunk : this.chunks) {
            sender.markChunkPendingToSend(chunk);
        }
        return sender;
    }

    private void checkFailingSend() {
        this.player.connection = this.connection(_ -> {
            throw new IllegalStateException("fixture send failure");
        });
        PlayerChunkSender failing = this.sender();
        try {
            failing.sendNextChunks(this.player);
            throw new AssertionError("send failure swallowed");
        } catch (IllegalStateException e) {
            check("fixture send failure".equals(e.getMessage()), "unexpected send failure");
        }
        check(ChunkPacketPreparation.current() == null, "failed sender leaked prepared buffers");
    }
}
