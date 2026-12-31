package com.synsenetwork.vanadium.stage;

/** Mixed into {@code ServerChunkCache}: the level's spawning and chunk-tick stage, for live checks. */
public interface ChunkStageAccess {
    ChunkStage vanadium$chunkStage();
}
