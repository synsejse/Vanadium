package com.synsenetwork.vanadium.session;

import net.minecraft.network.PacketListener;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.PacketType;
import net.minecraft.resources.Identifier;

/** A packet that tests tell apart by its number. */
record TestPacket(int id, boolean isTerminal) implements Packet<PacketListener> {
    private static final PacketType<TestPacket> TYPE =
            new PacketType<>(PacketFlow.CLIENTBOUND, Identifier.withDefaultNamespace("test"));

    TestPacket(int id) {
        this(id, false);
    }

    /** A group of packets with these numbers. */
    static PacketGroup group(int... ids) {
        Packet<?>[] packets = new Packet<?>[ids.length];
        for (int i = 0; i < ids.length; i++) {
            packets[i] = new TestPacket(ids[i]);
        }
        return PacketGroup.ofSmall(packets);
    }

    @Override
    public PacketType<TestPacket> type() {
        return TYPE;
    }

    @Override
    public void handle(PacketListener listener) {
        throw new UnsupportedOperationException("Nobody receives it");
    }
}
