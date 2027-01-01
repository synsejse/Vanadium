package com.synsenetwork.vanadium.travel;

import java.util.concurrent.Future;

/** Chunks that one journey has asked for, and that stay until it lets go of them. Server thread. */
public interface ChunkLoad extends AutoCloseable {
    /** Never waits. A failure is final. */
    Future.State state();

    /** Lets go of the chunks, whether they are there or not. Calling it again does nothing. */
    @Override
    void close();
}
