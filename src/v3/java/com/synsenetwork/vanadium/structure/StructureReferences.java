package com.synsenetwork.vanadium.structure;

import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.chunk.StructureAccess;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureStart;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * Which structures reach into one new chunk, and from which chunks. A worker finds them among the starts of the chunks
 * around it, which don't change any more. The chunk gets them on the dispatcher, through Minecraft's own methods.
 * Immutable. Any thread.
 */
public final class StructureReferences {
    /** In chunks, in each direction. Vanilla has the starts of no more at this step, and ignores what is farther. */
    private static final int RANGE = 8;
    private static final int LAST_BLOCK = 15;

    /** The starts of the chunks around. An interface so that the search can be tested without a level. */
    @FunctionalInterface
    public interface SourceChunks {
        /** In chunk coordinates. Their bounds must be known already, because finding them reads pieces that move. */
        Collection<StructureStart> startsAt(int chunkX, int chunkZ);
    }

    /** @param source the packed position of the chunk that has the start */
    private record Reference(Structure structure, long source) {
    }

    /** In vanilla's order, which the order within the saved sets depends on. */
    private final List<Reference> references;

    private StructureReferences(List<Reference> references) {
        this.references = references;
    }

    /** As {@code ChunkGenerator.createReferences} does, but changes nothing. */
    public static StructureReferences find(ChunkPos pos, SourceChunks sources) {
        int minBlockX = pos.getMinBlockX();
        int minBlockZ = pos.getMinBlockZ();
        List<Reference> found = new ArrayList<>();
        for (int chunkX = pos.x() - RANGE; chunkX <= pos.x() + RANGE; chunkX++) {
            for (int chunkZ = pos.z() - RANGE; chunkZ <= pos.z() + RANGE; chunkZ++) {
                for (StructureStart start : sources.startsAt(chunkX, chunkZ)) {
                    if (start.isValid() && start.getBoundingBox().intersects(minBlockX, minBlockZ,
                            minBlockX + LAST_BLOCK, minBlockZ + LAST_BLOCK)) {
                        found.add(new Reference(start.getStructure(), ChunkPos.pack(chunkX, chunkZ)));
                    }
                }
            }
        }
        return new StructureReferences(found);
    }

    /**
     * Adds them to the chunk that they were found for. If there are none, the dispatcher has nothing to do and isn't
     * asked.
     *
     * @return the chunk, once it has them. It fails if the dispatcher refuses or Minecraft throws
     */
    public <T extends StructureAccess> CompletableFuture<T> addTo(T chunk, StructureManager structures,
            ChunkDispatcher dispatcher) {
        if (this.references.isEmpty()) {
            return CompletableFuture.completedFuture(chunk);
        }

        // Attach the writes before dispatch. Even a dispatcher that starts at once runs them on its own thread.
        CompletableFuture<Void> dispatched = new CompletableFuture<>();
        CompletableFuture<T> result = dispatched.thenApply(_ -> {
            for (Reference reference : this.references) {
                structures.addReferenceForStructure(reference.structure, reference.source, chunk);
            }
            return chunk;
        });
        try {
            dispatcher.dispatch(() -> dispatched.complete(null));
        } catch (Throwable refusal) {
            dispatched.completeExceptionally(refusal);
        }
        return result;
    }
}
