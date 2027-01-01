package com.synsenetwork.vanadium.diagnostics;

import jdk.jfr.Category;
import jdk.jfr.Description;
import jdk.jfr.Event;
import jdk.jfr.Label;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;
import jdk.jfr.Threshold;
import org.jspecify.annotations.Nullable;

/** The server thread waited for a chunk, which it should not have to. */
@Name("vanadium.ChunkWait")
@Label("Vanadium Chunk Wait")
@Category("Vanadium")
@Description("The server thread did nothing but wait for a chunk; the stack trace shows what needed it")
@StackTrace(true)
@Threshold("1 ms")
public final class ChunkWaitEvent extends Event {
    @Label("Chunk X")
    public int x;

    @Label("Chunk Z")
    public int z;

    @Label("Status")
    public @Nullable String status;
}
