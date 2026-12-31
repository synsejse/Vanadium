package com.synsenetwork.vanadium.network

import io.netty.buffer.ByteBuf
import io.netty.buffer.Unpooled
import io.netty.handler.codec.EncoderException
import io.netty.util.concurrent.FastThreadLocal
import java.util.function.Supplier
import java.util.zip.Deflater
import java.util.zip.Inflater
import net.fabricmc.fabric.api.networking.v1.context.PacketContext
import net.fabricmc.fabric.api.networking.v1.context.PacketContextProvider
import net.minecraft.network.ProtocolInfo
import net.minecraft.network.VarInt
import net.minecraft.network.codec.StreamCodec
import net.minecraft.network.protocol.BundlePacket
import net.minecraft.network.protocol.Packet
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket

/**
 * Turns packets into the frames that vanilla's encoder, compressor and prepender put on the wire, without the buffer
 * each of the three allocates per packet. One per thread ([get]): the scratch buffers and the deflater are reused.
 *
 * A threshold is a connection's compression setting: below 0 frames carry no compression field, and a packet of at
 * least that many bytes is deflated.
 */
class FrameEncoder private constructor() {
    private val body = Unpooled.buffer(1024)
    private val compressed = Unpooled.buffer(1024)
    private val deflater = lazy(LazyThreadSafetyMode.NONE) { Deflater() }
    private val inflater = lazy(LazyThreadSafetyMode.NONE) { Inflater() }
    private val everybody = Everybody()

    /** Stands in for the receiver while a packet is encoded for all of them, and notes whether a codec asked about them. */
    private class Everybody : PacketContext, PacketContextProvider {
        var asked = false

        override fun getPacketContext(): PacketContext = this

        override fun <T : Any> get(key: PacketContext.ReadKey<T>): T? {
            asked = true
            return null
        }

        override fun <T : Any> set(key: PacketContext.Key<T>, value: T?) {
            asked = true
        }
    }

    /** Runs [work], in which [encode] makes frames for any number of receivers. */
    fun <T : Any> forEverybody(work: Supplier<T>): T = PacketContext.supplyWithContext(everybody, work)

    /**
     * Appends [packet]'s frame to [out], or a bundle's frames. False, with nothing appended, for a packet that has to
     * take the pipeline: one that ends the protocol, a custom payload, which Fabric may split, and one that fails to
     * encode, which fails there again and is reported to its connection as in vanilla. And, while encoding
     * [forEverybody], for one that depends on who gets it: a mod may adapt it to the receiver's client.
     */
    fun encode(packet: Packet<*>, protocol: ProtocolInfo<*>, threshold: Int, out: ByteBuf): Boolean {
        val start = out.writerIndex()
        var complete = true
        everybody.asked = false
        try {
            if (packet is BundlePacket<*>) {
                checkNotNull(protocol.bundlerInfo()) { "a bundle in a protocol without bundles" }.unbundlePacket(packet) { part ->
                    complete = complete && encodeOne(part, protocol, threshold, out)
                }
            } else {
                complete = encodeOne(packet, protocol, threshold, out)
            }
        } catch (_: Throwable) {
            complete = false
        }
        if (everybody.asked) complete = false
        if (!complete) out.writerIndex(start)
        return complete
    }

    private fun encodeOne(packet: Packet<*>, protocol: ProtocolInfo<*>, threshold: Int, out: ByteBuf): Boolean {
        if (packet is ClientboundCustomPayloadPacket || packet.isTerminal) return false
        body.clear()
        @Suppress("UNCHECKED_CAST")
        (protocol.codec() as StreamCodec<ByteBuf, Packet<*>>).encode(body, packet)
        val length = body.readableBytes()
        if (threshold in 0..length) {
            deflate(length)
            writeLength(VarInt.getByteSize(length) + compressed.readableBytes(), out)
            VarInt.write(out, length)
            out.writeBytes(compressed)
            return true
        }
        if (threshold < 0) {
            writeLength(length, out)
        } else {
            writeLength(length + 1, out)
            out.writeByte(0)
        }
        out.writeBytes(body)
        return true
    }

    private fun writeLength(length: Int, out: ByteBuf) {
        if (length > MAX_FRAME_LENGTH) throw EncoderException("Packet too large: $length bytes in one frame")
        VarInt.write(out, length)
    }

    private fun deflate(length: Int) {
        if (length > MAX_BODY_LENGTH) throw EncoderException("Packet too big: $length bytes to compress")
        val deflater = deflater.value
        compressed.clear()
        try {
            deflater.setInput(body.array(), body.arrayOffset(), length)
            deflater.finish()
            while (!deflater.finished()) {
                compressed.ensureWritable(DEFLATE_CHUNK)
                val written = deflater.deflate(compressed.array(), compressed.arrayOffset() + compressed.writerIndex(), DEFLATE_CHUNK)
                compressed.writerIndex(compressed.writerIndex() + written)
            }
        } finally {
            deflater.reset()
        }
    }

    /**
     * Reads [frames] made with [threshold] and hands each packet to [each] as vanilla's encoder would have written it,
     * neither framed nor compressed. [each] owns the buffer it gets.
     */
    fun unframe(frames: ByteBuf, threshold: Int, each: (ByteBuf) -> Unit) {
        while (frames.isReadable) {
            val frame = frames.readSlice(VarInt.read(frames))
            val inflatedLength = if (threshold < 0) 0 else VarInt.read(frame)
            each(if (inflatedLength == 0) frame.retain() else inflate(frame, inflatedLength))
        }
    }

    private fun inflate(frame: ByteBuf, length: Int): ByteBuf {
        val input = ByteArray(frame.readableBytes())
        frame.readBytes(input)
        val output = ByteArray(length)
        val inflater = inflater.value
        try {
            inflater.setInput(input)
            check(inflater.inflate(output) == length) { "a frame of $length bytes inflated to another length" }
        } finally {
            inflater.reset()
        }
        return Unpooled.wrappedBuffer(output)
    }

    companion object {
        /** Vanilla's limits: a frame length has at most three VarInt bytes, and a packet to compress 8 MiB. */
        private const val MAX_FRAME_LENGTH = (1 shl 21) - 1
        private const val MAX_BODY_LENGTH = 1 shl 23
        private const val DEFLATE_CHUNK = 8192

        private val local = object : FastThreadLocal<FrameEncoder>() {
            override fun initialValue() = FrameEncoder()
        }

        fun get(): FrameEncoder = local.get()
    }
}
