package com.synsenetwork.vanadium.tracking;

import com.synsenetwork.vanadium.session.PacketOutput;
import com.synsenetwork.vanadium.session.PacketOutput.Admission;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundRespawnPacket;
import org.jspecify.annotations.Nullable;

import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The play phase of one connection, as the motion of entities sees it: owns the connection's {@link PacketOutput}, and
 * replaces the {@link StreamMarker}s among what vanilla sends. Vanilla's packets don't go through the output, but both
 * are written by the same event loop, which {@link #atWrite} relies on.
 */
public final class ObserverSession implements AutoCloseable {
    private final PacketOutput output;

    /** Pairings whose motion the full output refused. Each is in here at most once. */
    private final Queue<Pairing> refused = new ConcurrentLinkedQueue<>();

    /** Calls of {@link #retry} that are not worked off. Whoever raises it from 0 retries for all of them. */
    private final AtomicInteger retries = new AtomicInteger();

    /** Counts the respawn packets, each of which can give the client another level. Only the event loop uses it. */
    private int world;

    /** @param output the connection's, which this closes */
    public ObserverSession(PacketOutput output) {
        this.output = output;
        output.onSpace(this::retry);
    }

    public PacketOutput output() {
        return this.output;
    }

    /**
     * What to write in place of a packet whose turn has come, or null for nothing. The connection's event loop, for
     * every packet and directly before it is written.
     */
    public @Nullable Packet<?> atWrite(Packet<?> packet) {
        if (packet instanceof StreamMarker marker) {
            return marker.atWrite(this);
        }
        if (packet instanceof ClientboundRespawnPacket) {
            this.world++;
        }
        if (packet.isTerminal()) {
            // The server thread ends the play phase a moment later. Nothing of it can be encoded from here on.
            this.output.close();
        }
        return packet;
    }

    /** The event loop. */
    int world() {
        return this.world;
    }

    /** Gives the pairing's motion a place in the stream, later if there is no space. Any thread. */
    void append(Pairing pairing) {
        if (this.output.tryAppendSoon(pairing.group()) == Admission.FULL) {
            this.refused.add(pairing);
            // There may have been space again before it was in the queue.
            this.retry();
        }
    }

    /** Ends with the play phase. What is not written is dropped, and the connection stays open. */
    @Override
    public void close() {
        this.output.close();
    }

    private void retry() {
        if (this.retries.getAndIncrement() != 0) {
            return;
        }

        int seen = 1;
        do {
            this.appendRefused();
            seen = this.retries.addAndGet(-seen);
        } while (seen != 0);
    }

    /** Ends when the output is full again, which then tells of space once more. */
    private void appendRefused() {
        for (Pairing next = this.refused.peek(); next != null; next = this.refused.peek()) {
            if (!next.isOver() && this.output.tryAppendSoon(next.group()) == Admission.FULL) {
                return;
            }
            this.refused.remove();
        }
    }
}
