package com.synsenetwork.vanadium.network;

import com.synsenetwork.vanadium.Vanadium;
import it.unimi.dsi.fastutil.objects.ReferenceLinkedOpenHashSet;
import net.minecraft.network.PacketProcessor;
import net.minecraft.network.protocol.game.ClientboundBlockChangedAckPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.util.profiling.Profiler;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.Set;

/**
 * Handles what players send as soon as it arrives ({@code inputOnArrival}) while the server waits for its next tick.
 * Vanilla keeps it for the start of that tick, 25 ms later on average, in which the server thread had nothing to do. No
 * tick runs in between, so a packet does the same either way; only its answer is earlier.
 *
 * <p>A round ends as a tick does: with the changed blocks, then their acknowledgements (a client that gets those first
 * shows the old block for a moment), then one flush per connection. Server thread only, except where noted.
 */
public final class PlayerInput {
    /** How long the server thread sleeps at most while a player could send something. */
    private static final long POLL_NANOS = 1_000_000L;

    /**
     * How long a round goes on. Players who together send more than this thread can handle would otherwise keep the
     * next tick from ever starting, as they do in vanilla.
     */
    private static final long ROUND_NANOS = 10_000_000L;

    private final MinecraftServer server;

    /** What players sent who have to wait for their chunks. */
    private final List<HeldInput> waiting = new ArrayList<>();

    /** Where the running round has sent something. It flushes them when it ends. */
    private final Set<Outbox> answered = new ReferenceLinkedOpenHashSet<>();

    /** The thread that is handling a round. Any thread reads it, but only that one ever finds itself there. */
    private @Nullable Thread handling;

    public PlayerInput(MinecraftServer server) {
        this.server = server;
    }

    /** Whether the time between ticks has rounds. Without them vanilla handles everything when a tick starts. */
    public boolean isEnabled() {
        return Vanadium.config().enabled && Vanadium.config().inputOnArrival;
    }

    /** Shortens the sleep before the next tick, {@code nanos}, while a player could send something. */
    public long parkNanos(long nanos) {
        if (!this.isEnabled() || this.server.getPlayerCount() == 0) {
            return nanos;
        }
        return Math.min(nanos, POLL_NANOS);
    }

    /** One round, if there is anything to handle. */
    public void handle() {
        Queue<PacketProcessor.ListenerAndPacket<?>> packets = this.server.packetProcessor().packetsToBeHandled;
        if (packets.isEmpty() && !this.canResume()) {
            return;
        }

        this.handling = Thread.currentThread();
        try {
            this.resumeWaiting();

            long end = System.nanoTime() + ROUND_NANOS;
            while (System.nanoTime() < end) {
                PacketProcessor.ListenerAndPacket<?> packet = packets.poll();
                if (packet == null) {
                    break;
                }

                packet.handle();
            }

            this.sendBlockChanges();
        } finally {
            this.handling = null;
            this.answered.forEach(Outbox::flush);
            this.answered.clear();
        }
    }

    private void sendBlockChanges() {
        for (ServerLevel level : this.server.getAllLevels()) {
            level.getChunkSource().broadcastChangedChunks(Profiler.get());
        }
        for (ServerPlayer player : this.server.getPlayerList().getPlayers()) {
            ServerGamePacketListenerImpl connection = player.connection;
            if (connection.ackBlockChangesUpTo < 0) {
                continue;
            }

            connection.send(new ClientboundBlockChangedAckPacket(connection.ackBlockChangesUpTo));
            connection.ackBlockChangesUpTo = -1;
        }
    }

    /** Handles what waited for chunks that are there now. */
    public void resumeWaiting() {
        this.waiting.removeIf(HeldInput::resume);
    }

    /** Whether any of what waits can be handled now. */
    private boolean canResume() {
        for (HeldInput input : this.waiting) {
            if (input.canResume()) {
                return true;
            }
        }
        return false;
    }

    /** Has {@code input} handled as soon as the chunks it waits for are there. */
    void resumeLater(HeldInput input) {
        this.waiting.add(input);
    }

    /** Whether a round on this thread will flush {@code outbox} when it ends. Any thread. */
    boolean flushesLater(Outbox outbox) {
        if (this.handling != Thread.currentThread()) {
            return false;
        }

        this.answered.add(outbox);
        return true;
    }
}
