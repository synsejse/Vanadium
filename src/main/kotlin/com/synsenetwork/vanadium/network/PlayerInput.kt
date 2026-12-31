package com.synsenetwork.vanadium.network

import net.minecraft.network.protocol.game.ClientboundBlockChangedAckPacket
import net.minecraft.server.MinecraftServer
import net.minecraft.util.profiling.Profiler

/**
 * Handles what players send as soon as it arrives while the server waits for its next tick. Vanilla keeps it for the start of
 * that tick, 25 ms later on average, in which the server thread had nothing to do. No tick runs in between, so a packet does
 * the same either way; only its answer is earlier.
 *
 * A round ends as a tick does: with the changed blocks, then their acknowledgements (a client that gets those first shows
 * the old block for a moment), then one flush per connection. Server thread only.
 */
object PlayerInput {
    /** How long the server thread sleeps at most while a player could send something. */
    private const val POLL_NANOS = 1_000_000L

    /**
     * How long a round goes on. Players who together send more than this thread can handle would otherwise keep the next tick
     * from ever starting, as they do in vanilla.
     */
    private const val ROUND_NANOS = 10_000_000L

    /** The thread that is handling a round. Any thread reads it, but only that one ever finds itself there. */
    private var handling: Thread? = null
    private val answered = ArrayList<Outbox>()

    /** What players sent who have to wait for their chunks. */
    internal val waiting = ArrayList<HeldInput>()

    @JvmStatic
    fun handle(server: MinecraftServer) {
        val packets = server.packetProcessor().packetsToBeHandled
        if (packets.isEmpty() && waiting.none { it.canResume() }) return
        handling = Thread.currentThread()
        try {
            resumeWaiting()
            val end = System.nanoTime() + ROUND_NANOS
            while (System.nanoTime() < end) {
                val packet = packets.poll() ?: break
                packet.handle()
            }
            for (level in server.allLevels) level.chunkSource.broadcastChangedChunks(Profiler.get())
            for (player in server.playerList.players) {
                val connection = player.connection
                if (connection.ackBlockChangesUpTo < 0) continue
                connection.send(ClientboundBlockChangedAckPacket(connection.ackBlockChangesUpTo))
                connection.ackBlockChangesUpTo = -1
            }
        } finally {
            handling = null
            for (outbox in answered) {
                outbox.answered = false
                outbox.flush()
            }
            answered.clear()
        }
    }

    /** Handles what waited for chunks that are there now. */
    @JvmStatic
    fun resumeWaiting() {
        waiting.removeIf { it.resume() }
    }

    /** Whether a round on this thread will flush [outbox] when it ends. */
    fun flushesLater(outbox: Outbox): Boolean {
        if (handling !== Thread.currentThread()) return false
        if (!outbox.answered) {
            outbox.answered = true
            answered.add(outbox)
        }
        return true
    }

    /** Shortens the sleep before the next tick, [nanos], while [server] has players. */
    @JvmStatic
    fun parkNanos(server: MinecraftServer, nanos: Long): Long = if (server.playerCount == 0) nanos else minOf(nanos, POLL_NANOS)
}
