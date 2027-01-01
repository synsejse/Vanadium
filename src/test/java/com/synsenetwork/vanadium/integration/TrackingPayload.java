package com.synsenetwork.vanadium.integration;

import net.fabricmc.fabric.api.networking.v1.EntityTrackingEvents;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * What a mod sends that keeps data of its own about entities on the clients: to whoever starts to see one, or stops.
 *
 * @param entity network ID
 * @param starts whether the player starts to see it
 */
record TrackingPayload(int entity, boolean starts) implements CustomPacketPayload {
    private static final Type<TrackingPayload> TYPE =
            new Type<>(Identifier.fromNamespaceAndPath("vanadium-integration", "tracking"));

    private static final StreamCodec<RegistryFriendlyByteBuf, TrackingPayload> CODEC = StreamCodec.composite(
            ByteBufCodecs.VAR_INT, TrackingPayload::entity, ByteBufCodecs.BOOL, TrackingPayload::starts,
            TrackingPayload::new);

    /** Listeners can't be taken back: they only serve the players of {@link TrackingChecks}. */
    static void register() {
        PayloadTypeRegistry.clientboundPlay().register(TYPE, CODEC);
        EntityTrackingEvents.START_TRACKING.register((entity, player) ->
                tell(player, new TrackingPayload(entity.getId(), true)));
        EntityTrackingEvents.STOP_TRACKING.register((entity, player) ->
                tell(player, new TrackingPayload(entity.getId(), false)));
    }

    private static void tell(ServerPlayer player, TrackingPayload payload) {
        check(player.level().getServer().isSameThread(),
                () -> "a mod's listener runs on " + Thread.currentThread().getName());
        if (player.getScoreboardName().startsWith(TrackingChecks.VIEWER)) {
            ServerPlayNetworking.send(player, payload);
        }
    }

    @Override
    public Type<TrackingPayload> type() {
        return TYPE;
    }
}
