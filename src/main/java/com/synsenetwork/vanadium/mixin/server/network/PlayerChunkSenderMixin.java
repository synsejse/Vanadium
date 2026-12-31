package com.synsenetwork.vanadium.mixin.server.network;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.chunk.ChunkPacketPreparation;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.PlayerChunkSender;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.List;

/** Serializes a batch's sections on the workers before its packets are made ({@link ChunkPacketPreparation}). */
@Mixin(PlayerChunkSender.class)
public abstract class PlayerChunkSenderMixin {
    @WrapMethod(method = "sendNextChunks")
    private void vanadium$sendBatch(ServerPlayer player, Operation<Void> original) {
        if (!Vanadium.config().enabled || !Vanadium.config().parallelChunkPackets) {
            original.call(player);
            return;
        }

        try (ChunkPacketPreparation _ = new ChunkPacketPreparation()) {
            original.call(player);
        }
    }

    @WrapOperation(method = "sendNextChunks", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/network/PlayerChunkSender;collectChunksToSend("
                    + "Lnet/minecraft/server/level/ChunkMap;Lnet/minecraft/world/level/ChunkPos;)Ljava/util/List;"))
    private List<LevelChunk> vanadium$preparePackets(PlayerChunkSender sender, ChunkMap map, ChunkPos pos,
                                                     Operation<List<LevelChunk>> original) {
        List<LevelChunk> chunks = original.call(sender, map, pos);
        VanadiumServer vanadium = VanadiumServer.instance();
        ChunkPacketPreparation batch = ChunkPacketPreparation.current();
        if (vanadium != null && batch != null) {
            batch.prepare(vanadium.scheduler(), chunks);
        }
        return chunks;
    }
}
