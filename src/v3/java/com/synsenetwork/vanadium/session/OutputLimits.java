package com.synsenetwork.vanadium.session;

/**
 * What one connection may hold back and how much of it one turn writes. A group is never split, so a turn can exceed
 * its share by the rest of one group.
 *
 * @param queuedPackets packets that wait for the client at most
 * @param queuedBytes their {@link PacketGroup#retainedBytes} at most
 * @param turnPackets packets after which other connections of the event loop get their turn
 * @param turnBytes retained bytes after which they do
 * @param stallNanos how long packets wait for a client that reads nothing before it is disconnected
 * @param gatherNanos how long after a turn a group of {@link PacketOutput#tryAppendSoon} waits for others to share the
 *                    next one with; 0 if it never does
 */
public record OutputLimits(int queuedPackets, long queuedBytes, int turnPackets, long turnBytes, long stallNanos,
                           long gatherNanos) {
    /**
     * Chosen, not measured: room for several ticks of a crowded hub, or for about 250 chunks. Motion gathers for a
     * small part of the 50 ms between two moves of an entity.
     */
    public static final OutputLimits DEFAULT =
            new OutputLimits(8192, 8L << 20, 512, 256L << 10, 15_000_000_000L, 2_000_000L);

    public OutputLimits {
        if (queuedPackets < 1 || queuedPackets > PacketOutput.MAX_PACKETS
                || queuedBytes < 1 || queuedBytes > PacketOutput.MAX_BYTES) {
            throw new IllegalArgumentException("Queue limits out of range: " + queuedPackets + " packets, "
                    + queuedBytes + " bytes");
        }
        if (turnPackets < 1 || turnBytes < 1 || stallNanos < 1) {
            throw new IllegalArgumentException("A turn's share and the stall limit must be positive");
        }
        if (gatherNanos < 0) {
            throw new IllegalArgumentException("Groups can't gather for " + gatherNanos + " ns");
        }
    }

    /** Limits with which no group waits for others. */
    public OutputLimits(int queuedPackets, long queuedBytes, int turnPackets, long turnBytes, long stallNanos) {
        this(queuedPackets, queuedBytes, turnPackets, turnBytes, stallNanos, 0);
    }
}
