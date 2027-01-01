package com.synsenetwork.vanadium.session;

import net.minecraft.network.protocol.Packet;

import java.util.ArrayList;
import java.util.List;

/**
 * Packets that reach a client in this order, with no other packet of its session between them. Everything in it is
 * immutable: several connections can share a group, and each encodes it on its own event loop.
 *
 * @param retainedBytes what a slow client is charged for keeping the group: about the size of its contents
 */
public record PacketGroup(List<Packet<?>> packets, long retainedBytes) {
    public static final PacketGroup EMPTY = new PacketGroup(List.of(), 0);

    /** The charge for a packet of a few fields, its objects included. */
    private static final int SMALL_PACKET_BYTES = 128;

    public PacketGroup {
        packets = List.copyOf(packets);
        if (retainedBytes < packets.size()) {
            throw new IllegalArgumentException("A group is charged at least a byte for each of its packets, not "
                    + retainedBytes + " for " + packets.size());
        }
    }

    /** Packets of a few fields each. Chunks, light and large lists need a group that says what they retain. */
    public static PacketGroup ofSmall(Packet<?>... packets) {
        return new PacketGroup(List.of(packets), (long) packets.length * SMALL_PACKET_BYTES);
    }

    public boolean isEmpty() {
        return this.packets.isEmpty();
    }

    /** This group, and a packet of a few fields at its end. */
    PacketGroup withSmall(Packet<?> last) {
        List<Packet<?>> extended = new ArrayList<>(this.packets.size() + 1);
        extended.addAll(this.packets);
        extended.add(last);
        return new PacketGroup(extended, this.retainedBytes + SMALL_PACKET_BYTES);
    }
}
