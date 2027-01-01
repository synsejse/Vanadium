package com.synsenetwork.vanadium.interest;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.network.protocol.Packet;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerPlayerConnection;
import net.minecraft.world.level.ChunkPos;

/** A player without a server, who has every chunk that isn't {@link #missing}. */
final class TestViewer implements Sight, ServerPlayerConnection {
    final LongSet missing = new LongOpenHashSet();
    double x;
    double z;
    int viewBlocks = 96;

    /** Of all ranges, as in the server's settings. */
    int percent = 100;

    /** What {@link TestTracker#isHidden} entities don't show themselves to. */
    boolean isStranger = true;

    TestViewer(double x, double z) {
        this.x = x;
        this.z = z;
    }

    @Override
    public ServerPlayerConnection viewer() {
        return this;
    }

    @Override
    public double x() {
        return this.x;
    }

    @Override
    public double z() {
        return this.z;
    }

    @Override
    public int viewBlocks() {
        return this.viewBlocks;
    }

    @Override
    public boolean hasChunk(int chunkX, int chunkZ) {
        return !this.missing.contains(ChunkPos.pack(chunkX, chunkZ));
    }

    @Override
    public int scaled(int range) {
        return this.percent * range / 100;
    }

    @Override
    public ServerPlayer getPlayer() {
        throw new UnsupportedOperationException();
    }

    @Override
    public void send(Packet<?> packet) {
        throw new UnsupportedOperationException();
    }
}
