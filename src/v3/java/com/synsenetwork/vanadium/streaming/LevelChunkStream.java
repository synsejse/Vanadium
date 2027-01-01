package com.synsenetwork.vanadium.streaming;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.jspecify.annotations.Nullable;

/**
 * A chunk of a level on its way to its players. A turn encodes its blocks and biomes, which all its packets share until
 * one of them changes.
 *
 * <p>Nothing else is copied ahead. Each packet gets the live light, heightmaps and block entities when it is made. To
 * compare copied light would cost as much as to copy it, many block entities change without telling anybody, and only
 * the server thread can ask them.
 */
public final class LevelChunkStream extends ChunkStream {
    private final ServerLevel level;
    private final LevelChunk chunk;

    /** The sections' {@link StreamingSectionAccess#vanadium$edits} when they were last copied. */
    private final int[] copiedEdits;

    LevelChunkStream(ServerLevel level, LevelChunk chunk) {
        super(chunk.getPos().pack());
        this.level = level;
        this.chunk = chunk;
        this.copiedEdits = new int[chunk.getSections().length];
    }

    @Override
    RecordedSections capture() {
        LevelChunkSection[] sections = this.chunk.getSections();
        SectionRecorder recorder = new SectionRecorder();
        try {
            for (int i = 0; i < sections.length; i++) {
                sections[i].write(recorder);
                this.copiedEdits[i] = edits(sections[i]);
            }
            return recorder.finish();
        } finally {
            recorder.release();
        }
    }

    @Override
    boolean isCurrent() {
        LevelChunkSection[] sections = this.chunk.getSections();
        for (int i = 0; i < sections.length; i++) {
            if (this.copiedEdits[i] != edits(sections[i])) {
                return false;
            }
        }
        return true;
    }

    private static int edits(LevelChunkSection section) {
        return ((StreamingSectionAccess) section).vanadium$edits();
    }

    /**
     * The sections as a packet has them, not to be changed. Null if they aren't encoded, have changed since or are
     * asked for on another thread than the server's.
     */
    public byte @Nullable [] encodedSections() {
        if (!this.level.getServer().isSameThread()) {
            return null;
        }
        byte[] encoded = this.encoded();
        return encoded != null && this.isCurrent() ? encoded : null;
    }
}
