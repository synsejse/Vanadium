package com.synsenetwork.vanadium.live;

import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.ints.IntSet;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.ProtocolInfo;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.protocol.PacketType;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.GameProtocols;
import net.minecraft.network.protocol.game.ServerGamePacketListener;

import java.util.Set;

/** The play protocol as the clients of one server speak it. */
public record ClientProtocol(ProtocolInfo<ClientGamePacketListener> clientbound,
                             ProtocolInfo<ServerGamePacketListener> serverbound) {
    /** Neither in creative mode nor an operator. */
    private static final GameProtocols.Context PLAYER = new GameProtocols.Context() {
        @Override
        public boolean hasInfiniteMaterials() {
            return false;
        }

        @Override
        public boolean canUseCommandBlocks() {
            return false;
        }
    };

    public static ClientProtocol of(RegistryAccess registries) {
        return new ClientProtocol(
                GameProtocols.CLIENTBOUND_TEMPLATE.bind(RegistryFriendlyByteBuf.decorator(registries)),
                GameProtocols.SERVERBOUND_TEMPLATE.bind(RegistryFriendlyByteBuf.decorator(registries), PLAYER));
    }

    /** The network IDs of these packets in one phase of the protocol: a client can skip all others undecoded. */
    static IntSet ids(ProtocolInfo.Details phase, PacketType<?>... types) {
        Set<PacketType<?>> wanted = Set.of(types);
        IntSet ids = new IntOpenHashSet();
        phase.listPackets((type, id) -> {
            if (wanted.contains(type)) {
                ids.add(id);
            }
        });
        if (ids.size() != wanted.size()) {
            throw new IllegalStateException("the protocol lacks some of " + wanted);
        }
        return ids;
    }
}
