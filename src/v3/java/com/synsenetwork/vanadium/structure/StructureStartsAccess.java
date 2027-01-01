package com.synsenetwork.vanadium.structure;

import net.minecraft.server.level.GenerationChunkHolder;

/** What the chunk map of a level has for the step that creates structure starts. Any thread. */
public interface StructureStartsAccess {
    StructureStarts vanadium$structureStarts();

    /** For the steps of this chunk. */
    ChunkDispatcher vanadium$dispatcher(GenerationChunkHolder holder);
}
