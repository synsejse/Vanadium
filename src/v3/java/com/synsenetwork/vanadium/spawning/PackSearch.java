package com.synsenetwork.vanadium.spawning;

import com.synsenetwork.vanadium.terrain.TerrainSection;
import com.synsenetwork.vanadium.terrain.TerrainView;
import it.unimi.dsi.fastutil.HashCommon;
import net.minecraft.core.SectionPos;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * Lets packs wander from a start as vanilla's {@code NaturalSpawner.spawnCategoryForPosition} does, on captured
 * terrain, and keeps the places where a monster could stand. Its work is bounded: three packs of eight steps. Keeps
 * state during a search, so it belongs to one worker.
 */
final class PackSearch {
    /** Vanilla's, for each start. */
    private static final int PACKS = 3;

    /** Vanilla's: a step goes up to one block less than this along each axis. */
    private static final int STEP_BOUND = 6;

    /** Vanilla's packs of monsters have five at most. Those of a data pack end here. */
    static final int MAX_PACK_STEPS = 8;

    /** From one random number to the next, as in SplitMix64. */
    private static final long RANDOM_STEP = 0x9E3779B97F4A7C15L;

    private final SpawnMaterials materials;

    /** The rest is only there during a search. */
    private long random;
    private @Nullable TerrainView terrain;

    /** The last one that was read. */
    private @Nullable TerrainSection section;
    private boolean complete;

    PackSearch(SpawnMaterials materials) {
        this.materials = materials;
    }

    /**
     * Adds the sites of each pack that has some.
     *
     * @return false if terrain was missing, where no site is then. The view has been asked for it
     */
    boolean search(SpawnStart start, TerrainView terrain, List<SpawnSite[]> packs) {
        this.random = start.seed();
        this.terrain = terrain;
        this.complete = true;

        List<SpawnSite> sites = new ArrayList<>(MAX_PACK_STEPS);
        for (int pack = 0; pack < PACKS; pack++) {
            int x = start.x();
            int z = start.z();
            for (int step = 0; step < MAX_PACK_STEPS; step++) {
                x += this.nextInt(STEP_BOUND) - this.nextInt(STEP_BOUND);
                z += this.nextInt(STEP_BOUND) - this.nextInt(STEP_BOUND);
                if (this.hasRoom(x, start.y(), z)) {
                    sites.add(new SpawnSite(x, start.y(), z, step));
                }
            }
            if (!sites.isEmpty()) {
                packs.add(sites.toArray(new SpawnSite[0]));
                sites.clear();
            }
        }

        // Lets go of the images.
        this.terrain = null;
        this.section = null;
        return this.complete;
    }

    private boolean hasRoom(int x, int y, int z) {
        int below = this.stateId(x, y - 1, z);
        if (below < 0 || !this.materials.isGround(below)) {
            return false;
        }
        int feet = this.stateId(x, y, z);
        if (feet < 0 || !this.materials.isOpen(feet)) {
            return false;
        }
        int head = this.stateId(x, y + 1, z);
        return head >= 0 && this.materials.isOpen(head);
    }

    /** Negative if the section is missing. */
    private int stateId(int x, int y, int z) {
        int sectionX = SectionPos.blockToSectionCoord(x);
        int sectionY = SectionPos.blockToSectionCoord(y);
        int sectionZ = SectionPos.blockToSectionCoord(z);
        TerrainSection current = this.section;
        if (current == null || current.sectionX() != sectionX || current.sectionY() != sectionY
                || current.sectionZ() != sectionZ) {
            current = this.terrain.section(sectionX, sectionY, sectionZ);
            this.section = current;
        }
        if (current == null) {
            this.complete = false;
            return -1;
        }
        return current.stateId(x, y, z);
    }

    /** From 0 to {@code bound} - 1. */
    private int nextInt(int bound) {
        this.random += RANDOM_STEP;
        return (int) ((HashCommon.murmurHash3(this.random) >>> 33) * bound >>> 31);
    }
}
