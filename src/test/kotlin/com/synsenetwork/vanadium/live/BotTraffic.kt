package com.synsenetwork.vanadium.live

import java.util.concurrent.atomic.AtomicIntegerArray
import java.util.concurrent.atomic.AtomicLongArray
import java.util.concurrent.atomic.LongAdder
import jdk.jfr.Category
import jdk.jfr.Event
import jdk.jfr.Label
import jdk.jfr.Name
import jdk.jfr.StackTrace
import net.minecraft.network.protocol.game.GameProtocols

/** What all bots together received and felt since the last [take]. Written by the bots' event loops. */
internal class BotTraffic {
    val bytes = LongAdder()
    val packets = LongAdder()
    /** Position corrections: the server rejected a move or teleported the player. */
    val corrections = LongAdder()
    val census = Census()
    /** What the players of the crowd feel, and those who left it for new terrain. */
    val crowd = Delays("crowd")
    val travellers = Delays("travellers")

    /** CSV/JSON columns since the previous call. */
    fun take(): Map<String, Number> = linkedMapOf<String, Number>(
        "client_packets" to packets.sumThenReset(),
        "client_mb" to bytes.sumThenReset() / 1048576.0,
        "client_corrections" to corrections.sumThenReset(),
    ) + crowd.take()

    class Delays(private val who: String) {
        private val gaps = Histogram()
        private val acks = Histogram()

        /** Time between two reads of one client. Reads of the same flush are a few microseconds apart and do not count. */
        fun gap(nanos: Long) {
            if (nanos <= SAME_FLUSH_NANOS) return
            gaps.add(nanos)
            record("update gap", nanos)
        }

        /** Time from a client's block action to the server's acknowledgement. */
        fun acknowledged(nanos: Long) {
            acks.add(nanos)
            record("block ack", nanos)
        }

        private fun record(kind: String, nanos: Long) {
            if (nanos >= LONG_NANOS) LongDelay(who, kind, nanos).commit()
        }

        fun take(): Map<String, Number> = gaps.take("update_gap") + acks.take("block_ack")
    }

    /** Play packets and their bytes on the wire (compressed where they are), by network ID. */
    class Census {
        private val packets = AtomicLongArray(256)
        private val bytes = AtomicLongArray(256)

        /** Packets count only while this is set. */
        @Volatile
        var counting = false

        fun add(id: Int, size: Int) {
            if (!counting) return
            packets.incrementAndGet(id)
            bytes.addAndGet(id, size.toLong())
        }

        /** Lines of `type,packets,bytes`, most frequent first. */
        fun lines(): List<String> {
            val names = HashMap<Int, String>()
            GameProtocols.CLIENTBOUND_TEMPLATE.details().listPackets { type, id -> names[id] = type.id().path }
            return (0 until packets.length()).filter { packets.get(it) > 0 }.sortedByDescending { packets.get(it) }
                .map { "${names[it]},${packets.get(it)},${bytes.get(it)}" }
        }
    }

    /** Milliseconds, one bucket each; the last bucket holds everything longer. */
    private class Histogram {
        private val buckets = AtomicIntegerArray(10_001)

        fun add(nanos: Long) {
            buckets.incrementAndGet(minOf(nanos / 1_000_000, buckets.length() - 1L).toInt())
        }

        fun take(name: String): Map<String, Number> {
            val counts = IntArray(buckets.length()) { buckets.getAndSet(it, 0) }
            val total = counts.sumOf { it.toLong() }
            fun percentile(p: Double): Int {
                val rank = (p * total).toLong()
                var seen = 0L
                for (i in counts.indices) {
                    seen += counts[i]
                    if (seen > rank) return i
                }
                return 0
            }
            return linkedMapOf("${name}_count" to total, "${name}_p50_ms" to percentile(0.50), "${name}_p99_ms" to percentile(0.99),
                "${name}_max_ms" to counts.indexOfLast { it > 0 })
        }
    }

    /** A delay a player notices, recorded by its client when it is over, so a recording tells what happened meanwhile. */
    @Name("crowd.LongDelay")
    @Label("Long Delay")
    @Category("Vanadium")
    @StackTrace(false)
    private class LongDelay(@field:Label("Who") @JvmField val who: String, @field:Label("Kind") @JvmField val kind: String,
                            @field:Label("Nanoseconds") @JvmField val nanos: Long) : Event()

    private companion object {
        const val SAME_FLUSH_NANOS = 5_000_000L
        const val LONG_NANOS = 100_000_000L
    }
}
