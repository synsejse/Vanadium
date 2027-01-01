package com.synsenetwork.vanadium.streaming;

import io.netty.buffer.Unpooled;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.ints.IntList;
import net.minecraft.network.FriendlyByteBuf;

import java.util.ArrayList;
import java.util.List;

/**
 * Lets vanilla write a chunk's sections, but only copies the long arrays with their blocks and biomes, which are almost
 * all of it. A turn makes bytes of them later ({@link RecordedSections}). One per copy, whose maker releases it. Server
 * thread.
 */
final class SectionRecorder extends FriendlyByteBuf {
    /** Enough for the palettes of most chunks. In bytes. */
    private static final int INITIAL_CAPACITY = 1024;

    private final IntList offsets = new IntArrayList();
    private final List<long[]> longs = new ArrayList<>();

    SectionRecorder() {
        super(Unpooled.buffer(INITIAL_CAPACITY));
    }

    @Override
    public FriendlyByteBuf writeFixedSizeLongArray(long[] values) {
        // A section of a single block or biome has none.
        if (values.length > 0) {
            this.offsets.add(this.writerIndex());
            this.longs.add(values.clone());
        }
        return this;
    }

    /** Ends the recording: nothing can be written after it. */
    RecordedSections finish() {
        byte[] rest = new byte[this.readableBytes()];
        this.readBytes(rest);
        return new RecordedSections(rest, this.offsets.toIntArray(), this.longs.toArray(long[][]::new));
    }
}
