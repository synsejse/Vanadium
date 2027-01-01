package com.synsenetwork.vanadium.network;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.EncoderException;
import io.netty.util.concurrent.FastThreadLocal;
import net.fabricmc.fabric.api.networking.v1.context.PacketContext;
import net.fabricmc.fabric.api.networking.v1.context.PacketContextProvider;
import net.minecraft.network.VarInt;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.BundlePacket;
import net.minecraft.network.protocol.BundlerInfo;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * Turns packets into the frames that vanilla's encoder, compressor and prepender put on the wire, without the buffer
 * each of the three allocates per packet. One per thread ({@link #get}): the scratch buffers and the deflater are
 * reused.
 */
public final class FrameEncoder {
    /** Vanilla's limits: a frame length has at most three VarInt bytes, and a packet to compress 8 MiB. */
    private static final int MAX_FRAME_LENGTH = (1 << 21) - 1;
    private static final int MAX_BODY_LENGTH = 1 << 23;
    private static final int DEFLATE_CHUNK = 8192;

    private static final FastThreadLocal<FrameEncoder> LOCAL = new FastThreadLocal<>() {
        @Override
        protected FrameEncoder initialValue() {
            return new FrameEncoder();
        }
    };

    /** Stands in for the receivers while a packet is encoded for all of them, and notes if a codec asks about them. */
    private static final class Everybody implements PacketContext, PacketContextProvider {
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

    private final ByteBuf body = Unpooled.buffer(1024);
    private final ByteBuf compressed = Unpooled.buffer(1024);
    private final Everybody everybody = new Everybody();

    /** Null until this thread needs one: both hold memory outside the heap. */
    private @Nullable Deflater deflater;
    private @Nullable Inflater inflater;

    private FrameEncoder() {
    }

    /** The calling thread's. */
    public static FrameEncoder get() {
        return LOCAL.get();
    }

    /** Runs {@code work}, in which {@link #encode} makes frames for any number of receivers. */
    public <T> T forEverybody(Supplier<T> work) {
        return PacketContext.supplyWithContext(this.everybody, work);
    }

    /**
     * Appends {@code packet}'s frame to {@code out}, or a bundle's frames. False, with nothing appended, for a packet
     * that has to take the pipeline: one that ends the protocol, a custom payload, which Fabric may split, and one that
     * fails to encode, which fails there again and is reported to its connection as in vanilla. And, while encoding
     * {@link #forEverybody}, for one that depends on who gets it: a mod may adapt it to the receiver's client.
     */
    public boolean encode(Packet<?> packet, FrameFormat format, ByteBuf out) {
        int start = out.writerIndex();
        this.everybody.asked = false;

        boolean complete;
        try {
            complete = packet instanceof BundlePacket<?> bundle
                    ? this.encodeParts(bundle, format, out)
                    : this.encodeOne(packet, format, out);
        } catch (Throwable _) {
            complete = false;
        }

        if (!complete || this.everybody.asked) {
            out.writerIndex(start);
            return false;
        }
        return true;
    }

    /** {@link #encode}, for packets that can always be sent as a frame. */
    public void append(Packet<?> packet, FrameFormat format, ByteBuf out) {
        if (!this.encode(packet, format, out)) {
            throw new IllegalStateException("could not encode " + packet);
        }
    }

    private boolean encodeParts(BundlePacket<?> bundle, FrameFormat format, ByteBuf out) {
        BundlerInfo bundler = format.protocol().bundlerInfo();
        if (bundler == null) {
            return false;
        }

        List<Packet<?>> parts = new ArrayList<>();
        bundler.unbundlePacket(bundle, parts::add);
        for (Packet<?> part : parts) {
            if (!this.encodeOne(part, format, out)) {
                return false;
            }
        }
        return true;
    }

    private boolean encodeOne(Packet<?> packet, FrameFormat format, ByteBuf out) {
        if (packet instanceof ClientboundCustomPayloadPacket || packet.isTerminal()) {
            return false;
        }

        this.body.clear();
        @SuppressWarnings("unchecked")
        StreamCodec<ByteBuf, Packet<?>> codec =
                (StreamCodec<ByteBuf, Packet<?>>) (StreamCodec<?, ?>) format.protocol().codec();
        codec.encode(this.body, packet);
        int length = this.body.readableBytes();
        int threshold = format.threshold();
        if (threshold >= 0 && length >= threshold) {
            this.deflate(length);
            writeLength(VarInt.getByteSize(length) + this.compressed.readableBytes(), out);
            VarInt.write(out, length);
            out.writeBytes(this.compressed);
            return true;
        }

        if (threshold < 0) {
            writeLength(length, out);
        } else {
            writeLength(length + 1, out);
            out.writeByte(0);
        }
        out.writeBytes(this.body);
        return true;
    }

    private static void writeLength(int length, ByteBuf out) {
        if (length > MAX_FRAME_LENGTH) {
            throw new EncoderException("Packet too large: " + length + " bytes in one frame");
        }

        VarInt.write(out, length);
    }

    /** Deflates the first {@code length} bytes of {@link #body} into {@link #compressed}. */
    private void deflate(int length) {
        if (length > MAX_BODY_LENGTH) {
            throw new EncoderException("Packet too big: " + length + " bytes to compress");
        }
        if (this.deflater == null) {
            this.deflater = new Deflater();
        }

        this.compressed.clear();
        try {
            this.deflater.setInput(this.body.array(), this.body.arrayOffset(), length);
            this.deflater.finish();
            while (!this.deflater.finished()) {
                this.compressed.ensureWritable(DEFLATE_CHUNK);
                int written = this.deflater.deflate(this.compressed.array(),
                        this.compressed.arrayOffset() + this.compressed.writerIndex(), DEFLATE_CHUNK);
                this.compressed.writerIndex(this.compressed.writerIndex() + written);
            }
        } finally {
            this.deflater.reset();
        }
    }

    /**
     * Reads {@code frames} made with {@code threshold} and hands each packet to {@code each} as vanilla's encoder would
     * have written it, neither framed nor compressed. {@code each} owns the buffer it gets.
     */
    void unframe(ByteBuf frames, int threshold, Consumer<ByteBuf> each) {
        while (frames.isReadable()) {
            ByteBuf frame = frames.readSlice(VarInt.read(frames));
            int inflatedLength = threshold < 0 ? 0 : VarInt.read(frame);
            each.accept(inflatedLength == 0 ? frame.retain() : this.inflate(frame, inflatedLength));
        }
    }

    private ByteBuf inflate(ByteBuf frame, int length) {
        if (this.inflater == null) {
            this.inflater = new Inflater();
        }

        byte[] input = new byte[frame.readableBytes()];
        frame.readBytes(input);
        byte[] output = new byte[length];
        try {
            this.inflater.setInput(input);
            if (this.inflater.inflate(output) != length) {
                throw new IllegalStateException("a frame of " + length + " bytes inflated to another length");
            }
        } catch (DataFormatException e) {
            throw new IllegalStateException("a frame that is not deflated", e);
        } finally {
            this.inflater.reset();
        }
        return Unpooled.wrappedBuffer(output);
    }
}
