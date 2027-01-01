package com.synsenetwork.vanadium.live

import net.minecraft.core.RegistryAccess
import net.minecraft.network.ProtocolInfo
import net.minecraft.network.RegistryFriendlyByteBuf
import net.minecraft.network.protocol.game.ClientGamePacketListener
import net.minecraft.network.protocol.game.GameProtocols
import net.minecraft.network.protocol.game.ServerGamePacketListener

/** The play protocol as the clients of one server speak it. */
internal class ClientProtocol(registries: RegistryAccess) {
    val clientbound: ProtocolInfo<ClientGamePacketListener> =
        GameProtocols.CLIENTBOUND_TEMPLATE.bind(RegistryFriendlyByteBuf.decorator(registries))
    val serverbound: ProtocolInfo<ServerGamePacketListener> =
        GameProtocols.SERVERBOUND_TEMPLATE.bind(RegistryFriendlyByteBuf.decorator(registries), object : GameProtocols.Context {
            override fun hasInfiniteMaterials() = false
            override fun canUseCommandBlocks() = false
        })
}
