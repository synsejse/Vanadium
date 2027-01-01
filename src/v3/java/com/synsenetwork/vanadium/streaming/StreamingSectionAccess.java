package com.synsenetwork.vanadium.streaming;

/** Tells whether a section of a chunk still has the blocks and biomes that somebody copied. */
public interface StreamingSectionAccess {
    /**
     * Grows with every change and wraps around: only whether two results are equal means something. The thread that the
     * section belongs to.
     */
    int vanadium$edits();
}
