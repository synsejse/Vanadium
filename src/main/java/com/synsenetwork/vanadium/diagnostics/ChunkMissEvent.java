package com.synsenetwork.vanadium.diagnostics;

import jdk.jfr.Category;
import jdk.jfr.Description;
import jdk.jfr.Event;
import jdk.jfr.Label;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;
import org.jspecify.annotations.Nullable;

/** An attempt ended at a chunk that was not loaded ({@code TickAttempt}). */
@Name("vanadium.ChunkMiss")
@Label("Vanadium Chunk Miss")
@Category("Vanadium")
@Description("A tick, a block update or a search ended because this chunk was not loaded; the stack trace shows what "
        + "needed it")
@StackTrace(true)
public final class ChunkMissEvent extends Event {
    @Label("Chunk X")
    public int x;

    @Label("Chunk Z")
    public int z;

    @Label("Status")
    public @Nullable String status;
}
