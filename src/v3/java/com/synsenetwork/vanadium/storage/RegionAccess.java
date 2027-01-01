package com.synsenetwork.vanadium.storage;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.StreamTagVisitor;
import net.minecraft.world.level.ChunkPos;
import org.jspecify.annotations.Nullable;

import java.io.IOException;

/**
 * One region file, with the external files of its chunks. One thread at a time. {@link VanillaRegion} is the only one
 * outside of the tests, which hold and fail single operations of it here.
 */
interface RegionAccess extends AutoCloseable {
    /** Returns null for a chunk that isn't there, or that Minecraft finds damaged. */
    @Nullable CompoundTag read(ChunkPos pos) throws IOException;

    /** Shows nothing to the visitor where {@link #read} returns null. */
    void scan(ChunkPos pos, StreamTagVisitor visitor) throws IOException;

    /** @param data null to delete the chunk */
    void write(ChunkPos pos, @Nullable CompoundTag data) throws IOException;

    /** Returns once the device has what was written. */
    void flush() throws IOException;

    /** Flushes as well. Nothing may be called after it. */
    @Override
    void close() throws IOException;
}
