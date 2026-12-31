package com.synsenetwork.vanadium.chunk;

import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.config.VanadiumConfig;
import com.synsenetwork.vanadium.tick.PreparationKind;
import com.synsenetwork.vanadium.tick.TickScheduler;
import io.netty.buffer.Unpooled;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * The chunks that a thread is sending to a player, whose sections the workers serialize before the packets are made.
 * It belongs to one batch: the thread that creates it sends that batch and closes it. Block entities, whose callbacks
 * may be a mod's, and light stay with that thread.
 */
public final class ChunkPacketPreparation implements AutoCloseable {
    /** Fewer are not worth a wave. */
    private static final int MIN_CHUNKS = 4;

    /** C2ME may enlarge batches. What is beyond this is serialized as in vanilla, so that the buffers stay bounded. */
    private static final int MAX_CHUNKS = 64;

    private static final ThreadLocal<@Nullable ChunkPacketPreparation> CURRENT = new ThreadLocal<>();

    private final Map<LevelChunk, byte[]> payloads = new IdentityHashMap<>();

    public ChunkPacketPreparation() {
        CURRENT.set(this);
    }

    /** Of the batch that the calling thread is sending, or null. */
    public static @Nullable ChunkPacketPreparation current() {
        return CURRENT.get();
    }

    public void prepare(TickScheduler scheduler, List<LevelChunk> chunks) {
        VanadiumConfig config = Vanadium.config();
        if (!config.enabled || !config.parallelChunkPackets || chunks.size() < MIN_CHUNKS) {
            return;
        }

        int count = Math.min(MAX_CHUNKS, chunks.size());
        byte[][] serialized = new byte[count][];
        List<Runnable> jobs = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            int job = i;
            jobs.add(() -> serialized[job] = serializeSections(chunks.get(job)));
        }
        scheduler.prepare(PreparationKind.CHUNK_PACKETS, jobs);

        for (int i = 0; i < count; i++) {
            if (serialized[i] == null) {
                throw new IllegalStateException("the preparation wave skipped chunk " + i);
            }

            this.payloads.put(chunks.get(i), serialized[i]);
        }
    }

    /** The sections of {@code chunk} as they go into its packet, or null if they have not been prepared. */
    public byte @Nullable [] payload(LevelChunk chunk) {
        return this.payloads.get(chunk);
    }

    @Override
    public void close() {
        CURRENT.remove();
    }

    private static byte[] serializeSections(LevelChunk chunk) {
        int size = 0;
        for (LevelChunkSection section : chunk.getSections()) {
            size += section.getSerializedSize();
        }

        byte[] bytes = new byte[size];
        FriendlyByteBuf buffer = new FriendlyByteBuf(Unpooled.wrappedBuffer(bytes));
        try {
            buffer.writerIndex(0);
            ClientboundLevelChunkPacketData.extractChunkData(buffer, chunk);
            return bytes;
        } finally {
            buffer.release();
        }
    }
}
