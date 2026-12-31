package com.synsenetwork.vanadium.network

import com.synsenetwork.vanadium.Vanadium
import io.netty.buffer.ByteBuf
import io.netty.channel.Channel
import io.netty.channel.ChannelFutureListener
import io.netty.channel.ChannelOutboundHandler
import java.util.concurrent.atomic.AtomicBoolean
import net.fabricmc.fabric.api.networking.v1.context.PacketContext
import net.fabricmc.fabric.api.networking.v1.context.PacketContextProvider
import net.minecraft.network.CompressionEncoder
import net.minecraft.network.Connection
import net.minecraft.network.ProtocolInfo
import net.minecraft.network.Varint21LengthFieldPrepender
import net.minecraft.network.protocol.Packet
import org.jctools.queues.MpscUnboundedArrayQueue

/**
 * What a play connection sends, in order. Any thread appends without waiting; [flush] starts one event-loop task that
 * encodes everything queued into one buffer and writes it once, below the encoder, compressor and prepender.
 * Vanilla instead queues a task per packet, and its pipeline allocates about three buffers for each: with 100 players
 * among 1,300 entities (1,750 packets per player and tick) that took 190 of the server's 260 ms of CPU per tick.
 *
 * A packet broadcast to several players is encoded once, on the sending thread ([SharedPacket]).
 *
 * Some packets still take the pipeline, after everything queued before them: those with a listener and those
 * [FrameEncoder.encode] turns down. So does every packet when the pipeline has handlers this class does not know, when
 * the connection is in memory, and while batching is turned off.
 */
class Outbox(connection: Connection, private val channel: Channel, private val protocol: ProtocolInfo<*>) : Runnable {
    /** [Packet]s, [SharedPacket]s, [Tracked] packets and [Frames]. */
    private val queue = MpscUnboundedArrayQueue<Any>(QUEUE_CHUNK)
    private val scheduled = AtomicBoolean()
    private val packetContext = connection as PacketContextProvider
    private val threshold = (channel.pipeline().get("compress") as? CompressionEncoder)?.threshold ?: -1
    private val framed = knowsPipeline()
    private val batching: Boolean get() = framed && Vanadium.config().enabled && Vanadium.config().batchPackets

    /** Whether the server thread's round of [PlayerInput] flushes this when it ends; only that thread uses it. */
    internal var answered = false

    /** Only the event loop uses these. */
    private var draining = false
    private var drainAgain = false
    private var batch: ByteBuf? = null
    private var batchCapacity = MIN_BATCH

    /** A terminal packet was written: the encoder is gone, and what follows meets vanilla's error. */
    private var ended = false

    private class Tracked(val packet: Packet<*>, val listener: ChannelFutureListener)

    private class Frames(val bytes: ByteBuf, val threshold: Int)

    /** A packet more than one connection gets, and its frames for connections with [threshold]. */
    private class SharedPacket(val packet: Packet<*>, val threshold: Int, val frames: ByteArray)

    /** The packet this thread sent last: sending it again means a broadcast. */
    private class LastSent {
        var packet: Packet<*>? = null
        var shared: SharedPacket? = null

        /** Whether [packet] has turned out to need the pipeline, or to differ from receiver to receiver. */
        var isUnshareable = false
    }

    init {
        // Releases what is queued at that moment; sendFrames looks after what is added later.
        channel.closeFuture().addListener { drain() }
    }

    fun send(packet: Packet<*>, listener: ChannelFutureListener?) {
        if (listener != null) {
            queue.offer(Tracked(packet, listener))
            return
        }
        if (!batching) {
            queue.offer(packet)
            return
        }
        val last = lastSent.get()
        if (last.packet !== packet) {
            last.packet = packet
            last.shared = null
            last.isUnshareable = false
            queue.offer(packet)
            return
        }
        var shared = last.shared
        if (!last.isUnshareable && shared?.threshold != threshold) {
            shared = share(packet)
            last.shared = shared
            last.isUnshareable = shared == null
        }
        queue.offer(shared ?: packet)
    }

    /** Appends frames made with [threshold] ([FrameEncoder]); takes over the buffer. */
    fun sendFrames(frames: ByteBuf, threshold: Int) {
        queue.offer(Frames(frames, threshold))
        if (!channel.isActive) flush()
    }

    /** [flush], or once for everything a round of [PlayerInput] sends. */
    fun flushSoon() {
        if (!PlayerInput.flushesLater(this)) flush()
    }

    /** Has everything sent so far written and flushed. */
    fun flush() {
        if (channel.eventLoop().inEventLoop()) {
            drain()
        } else if (scheduled.compareAndSet(false, true)) {
            channel.eventLoop().execute(this)
        }
    }

    override fun run() {
        // Cleared first: whoever appends after this schedules another run, so nothing is left behind.
        scheduled.set(false)
        drain()
    }

    private fun drain() {
        // A failing write reports to the connection, which may send a disconnect.
        if (draining) {
            drainAgain = true
            return
        }
        draining = true
        try {
            do {
                drainAgain = false
                if (channel.isActive) {
                    PacketContext.runWithContext(packetContext, ::writeQueued)
                } else {
                    releaseQueued()
                }
            } while (drainAgain)
        } finally {
            draining = false
        }
    }

    private fun writeQueued() {
        while (true) {
            // After a terminal packet everything meets the pipeline, which has no protocol to encode with.
            val batching = batching && !ended
            when (val message = queue.poll()) {
                null -> break
                is Tracked -> writeThrough(message.packet, message.listener)
                is Frames -> writeFrames(message, batching && message.threshold == threshold)
                is SharedPacket -> if (batching) batch().writeBytes(message.frames) else writeThrough(message.packet, null)
                else -> {
                    val packet = message as Packet<*>
                    if (!batching || !FrameEncoder.get().encode(packet, protocol, threshold, batch())) writeThrough(packet, null)
                }
            }
            val written = batch
            if (written != null && written.readableBytes() >= MAX_BATCH) writeBatch()
        }
        writeBatch()
        channel.flush()
    }

    private fun writeThrough(packet: Packet<*>, listener: ChannelFutureListener?) {
        writeBatch()
        if (listener == null) channel.write(packet, channel.voidPromise()) else channel.write(packet).addListener(listener)
        if (packet.isTerminal) ended = true
    }

    private fun writeFrames(frames: Frames, batching: Boolean) {
        writeBatch()
        if (batching) {
            val prepender = channel.pipeline().context("prepender")
            prepender.write(frames.bytes, prepender.voidPromise())
            return
        }
        try {
            val encoder = channel.pipeline().context("encoder") ?: return
            FrameEncoder.get().unframe(frames.bytes, frames.threshold) { body -> encoder.write(body, encoder.voidPromise()) }
        } finally {
            frames.bytes.release()
        }
    }

    private fun batch(): ByteBuf {
        val current = batch
        if (current != null) return current
        val created = channel.alloc().ioBuffer(batchCapacity)
        batch = created
        return created
    }

    private fun writeBatch() {
        val written = batch ?: return
        batch = null
        // Fits the last batch, so steady traffic never grows a buffer.
        batchCapacity = (written.readableBytes() + written.readableBytes() / 4).coerceIn(MIN_BATCH, MAX_BATCH)
        if (!written.isReadable) {
            written.release()
            return
        }
        // Entering the pipeline here skips the handlers whose work the batch already contains, but not encryption.
        val prepender = channel.pipeline().context("prepender")
        prepender.write(written, prepender.voidPromise())
    }

    private fun releaseQueued() {
        while (true) {
            val message = queue.poll() ?: break
            if (message is Frames) message.bytes.release()
        }
    }

    private fun share(packet: Packet<*>): SharedPacket? {
        val out = channel.alloc().heapBuffer()
        try {
            val encoder = FrameEncoder.get()
            if (!encoder.forEverybody { encoder.encode(packet, protocol, threshold, out) }) return null
            val frames = ByteArray(out.readableBytes())
            out.readBytes(frames)
            return SharedPacket(packet, threshold, frames)
        } finally {
            out.release()
        }
    }

    /**
     * Whether the pipeline above the prepender is the one Minecraft and Fabric build, whose work batches already contain.
     * Any other outbound handler there wants to see each packet.
     */
    private fun knowsPipeline(): Boolean {
        val pipeline = channel.pipeline().toMap()
        if (pipeline["prepender"] !is Varint21LengthFieldPrepender) return false
        var above = false
        for ((name, handler) in pipeline) {
            if (name == "prepender") {
                above = true
            } else if (above && handler is ChannelOutboundHandler) {
                if (name !in KNOWN_HANDLERS || name == "compress" && handler !is CompressionEncoder) return false
            }
        }
        return true
    }

    companion object {
        private const val QUEUE_CHUNK = 128
        private const val MIN_BATCH = 1 shl 10
        private const val MAX_BATCH = 1 shl 18
        private val KNOWN_HANDLERS = setOf("compress", "encoder", "fabric:splitter", "unbundler", "hackfix")
        private val lastSent = ThreadLocal.withInitial(::LastSent)
    }
}
