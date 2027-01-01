package com.synsenetwork.vanadium.session;

import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandler;
import io.netty.channel.ChannelPipeline;
import net.minecraft.network.CompressionEncoder;
import net.minecraft.network.HandlerNames;
import net.minecraft.network.ProtocolInfo;
import net.minecraft.network.VarInt;
import net.minecraft.network.Varint21LengthFieldPrepender;
import net.minecraft.util.profiling.jfr.JvmProfiler;
import org.jspecify.annotations.Nullable;

import java.util.Map;
import java.util.Set;

/**
 * Gathers the frames of {@link SharedPacket}s for one connection in one buffer, and writes that below vanilla's
 * encoder, compression and prepender, whose work it already contains. Vanilla allocates a buffer in each of the three
 * and an entry in the channel's queue for every packet. Encryption comes below and stays vanilla's.
 *
 * <p>It owns the buffer until {@link #write} or {@link #release}. The event loop's, except for {@link #fits}.
 */
final class FrameBatch {
    /** The channel only counts what was written against its limit, so a batch is smaller than that. */
    private static final int MAX_BYTES = 1 << 14;
    private static final int MIN_BYTES = 1 << 8;

    /** Handlers above the prepender that do nothing else for a small packet than what a frame contains. */
    private static final Set<String> KNOWN_HANDLERS = Set.of(HandlerNames.COMPRESS, HandlerNames.ENCODER,
            "fabric:splitter", HandlerNames.UNBUNDLER, "hackfix");

    private final Channel channel;
    private final ProtocolInfo<?> protocol;

    /** Vanilla's: packets from this many bytes on are deflated. Below 0, frames have no field for it. */
    private final int compressionThreshold;

    private @Nullable ByteBuf frames;

    /** Follows the last batch. A slow client can have many in its queue, which should not be mostly empty. */
    private int capacity = MIN_BYTES;

    /** @param channel that is set up for {@code protocol} and {@link #fits} */
    FrameBatch(Channel channel, ProtocolInfo<?> protocol) {
        this.channel = channel;
        this.protocol = protocol;
        this.compressionThreshold = channel.pipeline().get(HandlerNames.COMPRESS) instanceof CompressionEncoder encoder
                ? encoder.getThreshold() : -1;
    }

    /** Whether nobody but vanilla and Fabric handles what is sent. Others have to see each packet. */
    static boolean fits(ChannelPipeline pipeline) {
        ChannelHandler compressor = pipeline.get(HandlerNames.COMPRESS);
        if (!(pipeline.get(HandlerNames.PREPENDER) instanceof Varint21LengthFieldPrepender)
                || compressor != null && !(compressor instanceof CompressionEncoder)) {
            return false;
        }

        boolean isAbove = false;
        for (Map.Entry<String, ChannelHandler> entry : pipeline) {
            if (entry.getKey().equals(HandlerNames.PREPENDER)) {
                isAbove = true;
            } else if (isAbove && entry.getValue() instanceof ChannelOutboundHandler
                    && !KNOWN_HANDLERS.contains(entry.getKey())) {
                return false;
            }
        }
        return true;
    }

    /** Adds the packet's frame. False, with nothing added, for one that vanilla has to compress or refuse. */
    boolean add(SharedPacket<?> packet) {
        byte[] body = packet.body(this.protocol);
        boolean hasCompressionField = this.compressionThreshold >= 0;
        if (hasCompressionField && body.length >= this.compressionThreshold) {
            return false;
        }
        int length = hasCompressionField ? body.length + 1 : body.length;
        if (VarInt.getByteSize(length) > Varint21LengthFieldPrepender.MAX_VARINT21_BYTES) {
            return false;
        }

        ByteBuf output = this.frames;
        if (output == null) {
            output = this.channel.alloc().ioBuffer(this.capacity);
            this.frames = output;
        }
        VarInt.write(output, length);
        if (hasCompressionField) {
            output.writeByte(0);
        }
        output.writeBytes(body);

        // As vanilla's encoder does.
        JvmProfiler.INSTANCE.onPacketSent(this.protocol.id(), packet.packet().type(), this.channel.remoteAddress(),
                body.length);
        if (output.readableBytes() >= MAX_BYTES) {
            this.write();
        }
        return true;
    }

    /** Hands the frames to the channel, in order with everything else that is written there. Does not flush. */
    void write() {
        ByteBuf written = this.frames;
        if (written == null) {
            return;
        }

        this.frames = null;
        this.capacity = Math.clamp(written.readableBytes() + written.readableBytes() / 4, MIN_BYTES, MAX_BYTES);
        ChannelHandlerContext prepender = this.channel.pipeline().context(HandlerNames.PREPENDER);
        if (prepender == null) {
            // A closed channel has lost its handlers.
            written.release();
            return;
        }
        prepender.write(written, prepender.voidPromise());
    }

    /** Drops what is not written. */
    void release() {
        if (this.frames != null) {
            this.frames.release();
            this.frames = null;
        }
    }
}
