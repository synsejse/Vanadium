package com.synsenetwork.vanadium.light;

import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import org.jspecify.annotations.Nullable;

/**
 * Copies the sections of a level's loaded chunks. A copy stays with its chunk until a block in it changes for the
 * light, so a lamp that is switched again and again only costs a new copy of its own section.
 */
final class LoadedLightInputs implements LightInputs {
    private final ServerLevel level;
    private final LightMaterials materials;

    LoadedLightInputs(ServerLevel level, LightMaterials materials) {
        this.level = level;
        this.materials = materials;
    }

    @Override
    public boolean hasSky() {
        return this.level.dimensionType().hasSkyLight();
    }

    @Override
    public boolean areLit(LongSet chunks) {
        for (long position : chunks) {
            LevelChunk chunk = this.level.getChunkSource()
                    .getChunkNow(ChunkPos.getX(position), ChunkPos.getZ(position));
            if (chunk == null || !chunk.isLightCorrect()) {
                return false;
            }
        }
        return true;
    }

    @Override
    public @Nullable LightSection known(int sectionX, int sectionY, int sectionZ) {
        int index = this.level.getSectionIndexFromSectionY(sectionY);
        if (index < 0 || index >= this.level.getSectionsCount()) {
            return LightSection.AIR;
        }
        return sections(this.chunk(sectionX, sectionZ))[index];
    }

    @Override
    public LightSection copy(int sectionX, int sectionY, int sectionZ) {
        LevelChunk chunk = this.chunk(sectionX, sectionZ);
        LightSection section = LightSection.capture(this.level, chunk, sectionY, this.materials);
        sections(chunk)[this.level.getSectionIndexFromSectionY(sectionY)] = section;
        return section;
    }

    @Override
    public SkySources sky(int chunkX, int chunkZ) {
        return SkySources.capture(this.level, this.chunk(chunkX, chunkZ));
    }

    private LevelChunk chunk(int chunkX, int chunkZ) {
        LevelChunk chunk = this.level.getChunkSource().getChunkNow(chunkX, chunkZ);
        if (chunk == null) {
            throw new IllegalStateException("Chunk " + chunkX + " " + chunkZ + " is not loaded");
        }
        return chunk;
    }

    private static @Nullable LightSection[] sections(LevelChunk chunk) {
        return ((LightSectionsAccess) chunk).vanadium$lightSections();
    }
}
