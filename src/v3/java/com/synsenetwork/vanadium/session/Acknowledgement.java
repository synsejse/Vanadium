package com.synsenetwork.vanadium.session;

import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketType;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundBlockChangedAckPacket;
import net.minecraft.network.protocol.game.GamePacketTypes;
import org.jspecify.annotations.Nullable;

/**
 * An acknowledgement while it waits in a {@link PacketOutput}. Vanilla sends the client to another level past the
 * output, and there the same numbers stand for other predictions. So whether it is still sent is decided when its turn
 * comes, on the event loop that also writes what vanilla sends. No transport ever sees it.
 *
 * @param view the {@link SessionRoute#viewLife} that the predictions are from
 */
record Acknowledgement(PredictionReceipts receipts, long view, ClientboundBlockChangedAckPacket packet)
        implements Packet<ClientGamePacketListener> {
    /** What to write in its place, or null for nothing. The event loop. */
    @Nullable Packet<?> atWrite() {
        return this.receipts.isForgotten(this.view) ? null : this.packet;
    }

    /** What it may become. */
    @Override
    public PacketType<ClientboundBlockChangedAckPacket> type() {
        return GamePacketTypes.CLIENTBOUND_BLOCK_CHANGED_ACK;
    }

    @Override
    public void handle(ClientGamePacketListener listener) {
        throw new IllegalStateException("A waiting acknowledgement was received as a packet");
    }
}
