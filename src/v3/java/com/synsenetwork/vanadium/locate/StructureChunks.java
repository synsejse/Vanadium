package com.synsenetwork.vanadium.locate;

import com.synsenetwork.vanadium.travel.ChunkLoad;
import net.minecraft.core.Holder;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.placement.ConcentricRingsStructurePlacement;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.concurrent.CompletableFuture;

/** The structures in the chunks of a level, as far as a {@link StructureScan} wants them. Server thread. */
interface StructureChunks extends AutoCloseable {
    /** What can be said about one place without its chunk. */
    enum Presence {
        ABSENT,
        PRESENT,
        /** Only the chunk's structure starts can tell. */
        NEEDS_CHUNK
    }

    /** @param structure the one that is there, and null unless it is {@link Presence#PRESENT} */
    record Sighting(Presence presence, @Nullable Holder<Structure> structure) {
        static final Sighting ABSENT = new Sighting(Presence.ABSENT, null);
        static final Sighting NEEDS_CHUNK = new Sighting(Presence.NEEDS_CHUNK, null);

        static Sighting present(Holder<Structure> structure) {
            return new Sighting(Presence.PRESENT, structure);
        }
    }

    /** Whether {@link #ringPositions} needs no wait. */
    boolean areRingsKnown();

    /** Null if the level doesn't have the placement. */
    @Nullable List<ChunkPos> ringPositions(ConcentricRingsStructurePlacement placement);

    /**
     * Looks at the places in the background.
     *
     * @param candidates nobody may change them
     * @return one for each of them, in the same order
     */
    CompletableFuture<Sighting[]> look(List<StructureWalk.Candidate> candidates);

    /** Has the chunk loaded or generated up to its structure starts. */
    ChunkLoad load(ChunkPos chunk);

    /** The first of these that starts in the chunk, or null. Only while a {@link #load} of it has succeeded. */
    @Nullable Holder<Structure> startIn(ChunkPos chunk, List<Holder<Structure>> structures);

    /** What is still looked at in the background ends soon and fails. Calling it again does nothing. */
    @Override
    void close();
}
