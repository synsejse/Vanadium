package com.synsenetwork.vanadium.travel;

import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.Heightmap;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;

/** Copies the blocks around an exit from a live level, a section at a time. */
final class LiveSiteCapture implements SiteCapture {
    private final ServerLevel level;
    private final int minX;
    private final int minZ;
    private final int maxX;
    private final int maxZ;
    private final int minY;
    private final int maxY;
    private final List<ChunkPos> chunks;
    private final SiteTerrain.Builder terrain;

    /** The next section: its chunk's index in {@link #chunks}, and its y coordinate. */
    private int chunkIndex;
    private int sectionY;

    /** Once all chunks within {@link SiteTerrain#RADIUS} blocks of the exit are loaded, as long as they stay so. */
    LiveSiteCapture(ServerLevel level, BlockPos exit) {
        this.level = level;
        this.minX = exit.getX() - SiteTerrain.RADIUS;
        this.minZ = exit.getZ() - SiteTerrain.RADIUS;
        this.maxX = exit.getX() + SiteTerrain.RADIUS;
        this.maxZ = exit.getZ() + SiteTerrain.RADIUS;
        this.minY = level.getMinY();
        // A portal stays below the roof of the Nether.
        this.maxY = Math.min(level.getMaxY(), level.getMinY() + level.getLogicalHeight() - 1);
        this.chunks = ChunkPos.rangeClosed(
                new ChunkPos(SectionPos.blockToSectionCoord(this.minX), SectionPos.blockToSectionCoord(this.minZ)),
                new ChunkPos(SectionPos.blockToSectionCoord(this.maxX), SectionPos.blockToSectionCoord(this.maxZ)))
                .toList();
        this.terrain = new SiteTerrain.Builder(exit, this.minY, this.maxY, SiteBounds.of(level.getWorldBorder()));
        this.sectionY = SectionPos.blockToSectionCoord(this.minY);
    }

    @Override
    public @Nullable SiteTerrain advance() {
        ChunkPos pos = this.chunks.get(this.chunkIndex);
        LevelChunk chunk = Objects.requireNonNull(this.level.getChunkSource().getChunkNow(pos.x(), pos.z()),
                () -> "the chunk " + pos + " has gone in spite of its ticket");
        if (this.sectionY == SectionPos.blockToSectionCoord(this.minY)) {
            this.copyTops(chunk);
        }

        LevelChunkSection section = chunk.getSection(chunk.getSectionIndexFromSectionY(this.sectionY));
        if (!section.hasOnlyAir()) {
            this.copyBlocks(pos, section);
        }

        this.sectionY++;
        if (this.sectionY > SectionPos.blockToSectionCoord(this.maxY)) {
            this.sectionY = SectionPos.blockToSectionCoord(this.minY);
            this.chunkIndex++;
        }
        return this.chunkIndex == this.chunks.size() ? this.terrain.build() : null;
    }

    private void copyTops(LevelChunk chunk) {
        ChunkPos pos = chunk.getPos();
        for (int z = Math.max(this.minZ, pos.getMinBlockZ()); z <= Math.min(this.maxZ, pos.getMaxBlockZ()); z++) {
            for (int x = Math.max(this.minX, pos.getMinBlockX()); x <= Math.min(this.maxX, pos.getMaxBlockX()); x++) {
                // The chunk says where the highest block is, and the level where the first free one is.
                this.terrain.setTop(x, z, chunk.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z) + 1);
            }
        }
    }

    private void copyBlocks(ChunkPos pos, LevelChunkSection section) {
        int firstY = SectionPos.sectionToBlockCoord(this.sectionY);
        int lastY = Math.min(this.maxY, firstY + SectionPos.SECTION_MAX_INDEX);
        for (int y = Math.max(this.minY, firstY); y <= lastY; y++) {
            for (int z = Math.max(this.minZ, pos.getMinBlockZ()); z <= Math.min(this.maxZ, pos.getMaxBlockZ()); z++) {
                for (int x = Math.max(this.minX, pos.getMinBlockX()); x <= Math.min(this.maxX, pos.getMaxBlockX());
                        x++) {
                    this.terrain.setBlock(x, y, z, section.getBlockState(SectionPos.sectionRelative(x),
                            SectionPos.sectionRelative(y), SectionPos.sectionRelative(z)));
                }
            }
        }
    }
}
