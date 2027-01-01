package com.synsenetwork.vanadium.streaming;

import com.synsenetwork.vanadium.turn.Turn;
import com.synsenetwork.vanadium.turn.TurnHandle;
import net.minecraft.world.level.ChunkPos;
import org.jspecify.annotations.Nullable;

/** Encodes one copy of a chunk: an owner with a single turn, so a chunk that takes long holds up no other. */
final class ChunkTurn implements Turn {
    private final long chunk;
    private final StreamingGate gate;

    /** The turn's, and null once it is over: what is encoded is kept for longer, and the copy is as large. */
    private @Nullable RecordedSections sections;

    /** Null until the turn is over. Nobody changes the array after that. */
    private volatile byte @Nullable [] encoded;

    /** @param chunk its packed position */
    ChunkTurn(long chunk, RecordedSections sections, StreamingGate gate) {
        this.chunk = chunk;
        this.sections = sections;
        this.gate = gate;
    }

    /** What the packet has of the chunk's sections, or null if it isn't there yet. Any thread. */
    byte @Nullable [] encoded() {
        return this.encoded;
    }

    @Override
    public void run(TurnHandle handle, int worker) {
        this.gate.encoding(this.chunk);
        RecordedSections copied = this.sections;
        if (copied != null) {
            this.encoded = copied.encode();
            this.sections = null;
        }
        handle.retire();
    }

    /** For the watchdog and crash reports. */
    @Override
    public String toString() {
        return "the packet of chunk " + ChunkPos.getX(this.chunk) + ", " + ChunkPos.getZ(this.chunk);
    }
}
