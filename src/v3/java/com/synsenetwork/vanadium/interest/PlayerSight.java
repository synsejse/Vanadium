package com.synsenetwork.vanadium.interest;

import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerPlayerConnection;

/** The live player's {@link Sight}, with the values that vanilla's own test reads. Server thread. */
record PlayerSight(ServerPlayer player, ChunkMap chunks, int viewBlocks) implements Sight {
    @Override
    public ServerPlayerConnection viewer() {
        return this.player.connection;
    }

    @Override
    public double x() {
        return this.player.getX();
    }

    @Override
    public double z() {
        return this.player.getZ();
    }

    @Override
    public boolean hasChunk(int chunkX, int chunkZ) {
        return this.chunks.isChunkTracked(this.player, chunkX, chunkZ);
    }

    @Override
    public int scaled(int range) {
        return this.player.level().getServer().getScaledTrackingDistance(range);
    }
}
