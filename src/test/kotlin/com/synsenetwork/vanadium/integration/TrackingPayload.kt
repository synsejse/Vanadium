package com.synsenetwork.vanadium.integration

import net.fabricmc.fabric.api.networking.v1.EntityTrackingEvents
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking
import net.minecraft.network.RegistryFriendlyByteBuf
import net.minecraft.network.codec.ByteBufCodecs
import net.minecraft.network.codec.StreamCodec
import net.minecraft.network.protocol.common.custom.CustomPacketPayload
import net.minecraft.resources.Identifier
import net.minecraft.server.level.ServerPlayer

/** What a mod sends that keeps data of its own about entities on the clients: to whoever starts to see one, or stops. */
internal class TrackingPayload(val entity: Int, val starts: Boolean) : CustomPacketPayload {
    override fun type() = TYPE

    companion object {
        private val TYPE = CustomPacketPayload.Type<TrackingPayload>(Identifier.fromNamespaceAndPath("vanadium-integration", "tracking"))
        private val CODEC: StreamCodec<RegistryFriendlyByteBuf, TrackingPayload> = StreamCodec.composite(
            ByteBufCodecs.VAR_INT, TrackingPayload::entity, ByteBufCodecs.BOOL, TrackingPayload::starts, ::TrackingPayload)

        /** Listeners cannot be taken back: they serve the players of [TrackingChecks] only. */
        fun register() {
            PayloadTypeRegistry.clientboundPlay().register(TYPE, CODEC)
            EntityTrackingEvents.START_TRACKING.register { entity, player -> tell(player, TrackingPayload(entity.id, true)) }
            EntityTrackingEvents.STOP_TRACKING.register { entity, player -> tell(player, TrackingPayload(entity.id, false)) }
        }

        private fun tell(player: ServerPlayer, payload: TrackingPayload) {
            check(player.level().server.isSameThread) { "a mod's listener runs on ${Thread.currentThread().name}" }
            if (player.scoreboardName.startsWith(TrackingChecks.VIEWER)) ServerPlayNetworking.send(player, payload)
        }
    }
}
