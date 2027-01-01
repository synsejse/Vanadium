package com.synsenetwork.vanadium.mixin.network.protocol.game;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.synsenetwork.vanadium.streaming.LevelChunkStream;
import com.synsenetwork.vanadium.streaming.StreamingChunkAccess;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.world.level.chunk.LevelChunk;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Gives all packets of a chunk the same bytes, where vanilla encodes the sections for each player again. It still takes
 * the heightmaps and block entities from the live chunk.
 */
@Mixin(ClientboundLevelChunkPacketData.class)
public abstract class StreamingChunkDataMixin {
    @Shadow
    @Final
    @Mutable
    private byte[] buffer;

    @WrapOperation(method = "<init>(Lnet/minecraft/world/level/chunk/LevelChunk;)V", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/network/protocol/game/ClientboundLevelChunkPacketData;calculateChunkSize("
                    + "Lnet/minecraft/world/level/chunk/LevelChunk;)I"))
    private int vanadium$needNoBuffer(LevelChunk chunk, Operation<Integer> original) {
        return vanadium$encoded(chunk) == null ? original.call(chunk) : 0;
    }

    /** Nothing can have changed the chunk since the method above: both run on the server thread. */
    @WrapOperation(method = "<init>(Lnet/minecraft/world/level/chunk/LevelChunk;)V", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/network/protocol/game/ClientboundLevelChunkPacketData;extractChunkData("
                    + "Lnet/minecraft/network/FriendlyByteBuf;Lnet/minecraft/world/level/chunk/LevelChunk;)V"))
    private void vanadium$shareSections(FriendlyByteBuf target, LevelChunk chunk, Operation<Void> original) {
        byte[] encoded = vanadium$encoded(chunk);
        if (encoded == null) {
            original.call(target, chunk);
        } else {
            this.buffer = encoded;
        }
    }

    @Unique
    private static byte @Nullable [] vanadium$encoded(LevelChunk chunk) {
        LevelChunkStream stream = ((StreamingChunkAccess) chunk).vanadium$stream();
        return stream == null ? null : stream.encodedSections();
    }
}
