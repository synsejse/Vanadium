package com.synsenetwork.vanadium.mixin.server.network;

import com.llamalad7.mixinextras.sugar.Local;
import com.synsenetwork.vanadium.interest.ChunkInterest;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.PlayerChunkSender;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Slice;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

/**
 * Vanilla tests a player's entities when the player moves, and sends the chunks later. Somebody who stands still by
 * then would not see what is in them until their next move.
 */
@Mixin(PlayerChunkSender.class)
public abstract class SentChunkInterestMixin {
    @Inject(method = "sendNextChunks", slice = @Slice(from = @At(value = "NEW",
            target = "net/minecraft/network/protocol/game/ClientboundChunkBatchFinishedPacket")),
            at = @At(value = "INVOKE", ordinal = 0, shift = At.Shift.AFTER,
                    target = "Lnet/minecraft/server/network/ServerGamePacketListenerImpl;"
                            + "send(Lnet/minecraft/network/protocol/Packet;)V"))
    private void vanadium$showSent(ServerPlayer player, CallbackInfo ci, @Local List<LevelChunk> sent) {
        ChunkInterest.of(player.level()).sent(player, sent);
    }
}
