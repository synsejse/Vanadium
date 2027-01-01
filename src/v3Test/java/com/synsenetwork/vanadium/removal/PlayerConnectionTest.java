package com.synsenetwork.vanadium.removal;

import net.minecraft.SharedConstants;
import net.minecraft.network.ProtocolInfo;
import net.minecraft.network.protocol.PacketType;
import net.minecraft.network.protocol.common.CommonPacketTypes;
import net.minecraft.network.protocol.configuration.ConfigurationPacketTypes;
import net.minecraft.network.protocol.configuration.ConfigurationProtocols;
import net.minecraft.network.protocol.game.GameProtocols;
import net.minecraft.network.protocol.handshake.HandshakePacketTypes;
import net.minecraft.network.protocol.handshake.HandshakeProtocols;
import net.minecraft.network.protocol.login.LoginPacketTypes;
import net.minecraft.network.protocol.login.LoginProtocols;
import net.minecraft.server.Bootstrap;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The connection has no Minecraft to ask for its packets' numbers, which change with the version. */
final class PlayerConnectionTest {
    @BeforeAll
    static void startMinecraft() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static Map<PacketType<?>, Integer> numbers(ProtocolInfo.DetailsProvider protocol) {
        Map<PacketType<?>, Integer> numbers = new HashMap<>();
        protocol.details().listPackets(numbers::put);
        return numbers;
    }

    @Test
    void theLoginHasMinecraftsNumbers() {
        assertEquals(PlayerConnection.INTENTION,
                numbers(HandshakeProtocols.SERVERBOUND_TEMPLATE).get(HandshakePacketTypes.CLIENT_INTENTION));

        Map<PacketType<?>, Integer> received = numbers(LoginProtocols.CLIENTBOUND_TEMPLATE);
        assertEquals(PlayerConnection.LOGIN_REFUSED, received.get(LoginPacketTypes.CLIENTBOUND_LOGIN_DISCONNECT));
        assertEquals(PlayerConnection.LOGIN_ENCRYPTION, received.get(LoginPacketTypes.CLIENTBOUND_HELLO));
        assertEquals(PlayerConnection.LOGIN_FINISHED, received.get(LoginPacketTypes.CLIENTBOUND_LOGIN_FINISHED));
        assertEquals(PlayerConnection.LOGIN_COMPRESSION, received.get(LoginPacketTypes.CLIENTBOUND_LOGIN_COMPRESSION));

        Map<PacketType<?>, Integer> sent = numbers(LoginProtocols.SERVERBOUND_TEMPLATE);
        assertEquals(PlayerConnection.HELLO, sent.get(LoginPacketTypes.SERVERBOUND_HELLO));
        assertEquals(PlayerConnection.LOGIN_ACKNOWLEDGED, sent.get(LoginPacketTypes.SERVERBOUND_LOGIN_ACKNOWLEDGED));
    }

    @Test
    void theConfigurationHasMinecraftsNumbers() {
        Map<PacketType<?>, Integer> received = numbers(ConfigurationProtocols.CLIENTBOUND_TEMPLATE);
        assertEquals(PlayerConnection.CONFIGURATION_DISCONNECT, received.get(CommonPacketTypes.CLIENTBOUND_DISCONNECT));
        assertEquals(PlayerConnection.CONFIGURATION_FINISHED,
                received.get(ConfigurationPacketTypes.CLIENTBOUND_FINISH_CONFIGURATION));
        assertEquals(PlayerConnection.CONFIGURATION_KEEP_ALIVE, received.get(CommonPacketTypes.CLIENTBOUND_KEEP_ALIVE));
        assertEquals(PlayerConnection.CONFIGURATION_KNOWN_PACKS,
                received.get(ConfigurationPacketTypes.CLIENTBOUND_SELECT_KNOWN_PACKS));

        Map<PacketType<?>, Integer> sent = numbers(ConfigurationProtocols.SERVERBOUND_TEMPLATE);
        assertEquals(PlayerConnection.FINISH_CONFIGURATION,
                sent.get(ConfigurationPacketTypes.SERVERBOUND_FINISH_CONFIGURATION));
        assertEquals(PlayerConnection.ANSWER_CONFIGURATION_KEEP_ALIVE,
                sent.get(CommonPacketTypes.SERVERBOUND_KEEP_ALIVE));
        assertEquals(PlayerConnection.SELECT_KNOWN_PACKS,
                sent.get(ConfigurationPacketTypes.SERVERBOUND_SELECT_KNOWN_PACKS));
    }

    @Test
    void theGameHasMinecraftsNumbers() {
        Map<PacketType<?>, Integer> received = numbers(GameProtocols.CLIENTBOUND_TEMPLATE);
        assertEquals(PlayerConnection.GAME_DISCONNECT, received.get(CommonPacketTypes.CLIENTBOUND_DISCONNECT));
        assertEquals(PlayerConnection.GAME_KEEP_ALIVE, received.get(CommonPacketTypes.CLIENTBOUND_KEEP_ALIVE));
        assertEquals(PlayerConnection.ANSWER_GAME_KEEP_ALIVE,
                numbers(GameProtocols.SERVERBOUND_TEMPLATE).get(CommonPacketTypes.SERVERBOUND_KEEP_ALIVE));
    }
}
