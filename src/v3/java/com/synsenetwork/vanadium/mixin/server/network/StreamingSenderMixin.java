package com.synsenetwork.vanadium.mixin.server.network;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.synsenetwork.vanadium.streaming.StreamingTurns;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.PlayerChunkSender;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

import java.util.List;

/**
 * Only lets chunks into a batch that {@link StreamingTurns} has ready. The size of the batches, their frame and the
 * client's feedback stay vanilla's, and so does the way to the connection: the entities in a chunk, its changes and
 * its removal all go that way, and must not overtake it.
 */
@Mixin(PlayerChunkSender.class)
public abstract class StreamingSenderMixin {
    @Shadow
    @Final
    private LongSet pendingChunks;

    @Shadow
    @Final
    private boolean memoryConnection;

    @Shadow
    private float batchQuota;

    @WrapOperation(method = "sendNextChunks", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/network/PlayerChunkSender;collectChunksToSend("
                    + "Lnet/minecraft/server/level/ChunkMap;Lnet/minecraft/world/level/ChunkPos;)Ljava/util/List;"))
    private List<LevelChunk> vanadium$collectReady(PlayerChunkSender sender, ChunkMap map, ChunkPos around,
            Operation<List<LevelChunk>> original, @Local(argsOnly = true) ServerPlayer player) {
        StreamingTurns streaming = StreamingTurns.of(player.level());
        if (streaming == null) {
            return original.call(sender, map, around);
        }
        // As in vanilla, a client in the same process has no limit.
        int limit = this.memoryConnection ? Integer.MAX_VALUE : Mth.floor(this.batchQuota);
        return streaming.collect(this.pendingChunks, limit, map, around);
    }
}
