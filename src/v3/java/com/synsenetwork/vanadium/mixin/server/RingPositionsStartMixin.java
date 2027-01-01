package com.synsenetwork.vanadium.mixin.server;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.synsenetwork.vanadium.structure.RingPositionsAccess;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Vanilla may start to tick before the strongholds have their places, and then the server thread waits for them in
 * {@code /locate} or for an eye of ender. Here the start, which runs the server's tasks until the first chunks are
 * there, goes on until every level knows them.
 */
@Mixin(MinecraftServer.class)
public abstract class RingPositionsStartMixin {
    @Shadow
    public abstract Iterable<ServerLevel> getAllLevels();

    /** A level that still searches counts as a pending chunk. Only the end of the loop depends on the number. */
    @ModifyExpressionValue(method = "prepareLevels", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ChunkLoadCounter;pendingChunks()I"))
    private int vanadium$awaitRingPositions(int pendingChunks) {
        int pending = pendingChunks;
        for (ServerLevel level : this.getAllLevels()) {
            RingPositionsAccess structures = (RingPositionsAccess) level.getChunkSource().getGeneratorState();
            if (!structures.vanadium$ringPositions().areKnown()) {
                pending++;
            }
        }
        return pending;
    }
}
