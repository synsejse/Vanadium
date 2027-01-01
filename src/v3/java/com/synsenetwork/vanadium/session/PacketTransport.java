package com.synsenetwork.vanadium.session;

import net.minecraft.network.protocol.Packet;

/**
 * Where a {@link PacketOutput} writes: a connection ({@link ConnectionTransport}), or a test that decides when the
 * client reads and when turns run. {@link #write}, {@link #writeShared}, {@link #flush}, {@link #disconnect} and
 * {@link #detach} are only called in a turn of the output, the others from any thread.
 */
public interface PacketTransport {
    /** Has {@code ready} run whenever the transport becomes writable and once it is closed, also if it already is. */
    void listen(Runnable ready);

    /**
     * Runs a turn later, never inside this call.
     *
     * @throws java.util.concurrent.RejectedExecutionException if nothing will run any more
     */
    void execute(Runnable turn);

    void schedule(Runnable task, long delayNanos);

    long nanoTime();

    boolean isOpen();

    /** Whether the client keeps up: false while too much of what was written waits for the socket. */
    boolean isWritable();

    void write(Packet<?> packet);

    /** As {@link #write}, for a packet whose bytes can be used again. They may stay here until {@link #flush}. */
    default void writeShared(SharedPacket<?> packet) {
        this.write(packet.packet());
    }

    void flush();

    /** Ends the connection of a client that has read nothing for {@code stalledNanos}. */
    void disconnect(long stalledNanos);

    /** Forgets the listener of {@link #listen}. The transport itself stays as it is. */
    void detach();
}
