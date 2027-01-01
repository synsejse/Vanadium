package com.synsenetwork.vanadium.storage;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.StreamTagVisitor;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.RegionFileStorage;
import org.jspecify.annotations.Nullable;

import java.io.IOException;

/**
 * A region file as Minecraft itself reads and writes it: names, sectors, external files, compression and checks are
 * all its own.
 *
 * @param storage only asked for chunks of one region, so it never has more than one file. It opens that one when it
 *         first needs it, and only creates it for a write.
 */
record VanillaRegion(RegionFileStorage storage) implements RegionAccess {
    @Override
    public @Nullable CompoundTag read(ChunkPos pos) throws IOException {
        return this.storage.read(pos);
    }

    @Override
    public void scan(ChunkPos pos, StreamTagVisitor visitor) throws IOException {
        this.storage.scanChunk(pos, visitor);
    }

    @Override
    public void write(ChunkPos pos, @Nullable CompoundTag data) throws IOException {
        this.storage.write(pos, data);
    }

    @Override
    public void flush() throws IOException {
        this.storage.flush();
    }

    @Override
    public void close() throws IOException {
        this.storage.close();
    }
}
