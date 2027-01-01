package com.synsenetwork.vanadium.terrain;

import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.LevelChunk;

import java.util.Arrays;

/**
 * An immutable section of 16×16×16 blocks with their collision shapes. Any thread may read it and make edited copies,
 * which share every page but the one that changed. Two reads that returned the same object saw the same terrain.
 */
public final class TerrainSection {
    private static final int PAGES_PER_AXIS = SectionPos.SECTION_SIZE / TerrainPage.SIZE;
    private static final int PAGES = PAGES_PER_AXIS * PAGES_PER_AXIS * PAGES_PER_AXIS;

    /** Shared by all sections of nothing but air, and never written. */
    private static final TerrainPage[] AIR_PAGES = new TerrainPage[PAGES];

    static {
        Arrays.fill(AIR_PAGES, TerrainPage.AIR);
    }

    private final int sectionX;
    private final int sectionY;
    private final int sectionZ;
    private final TerrainPage[] pages;
    private final boolean collisionFree;
    private final boolean largeShapes;

    private TerrainSection(int sectionX, int sectionY, int sectionZ, TerrainPage[] pages) {
        this.sectionX = sectionX;
        this.sectionY = sectionY;
        this.sectionZ = sectionZ;
        this.pages = pages;

        boolean collisionFree = true;
        boolean largeShapes = false;
        for (TerrainPage page : pages) {
            collisionFree &= page.isCollisionFree();
            largeShapes |= page.hasLargeShapes();
        }
        this.collisionFree = collisionFree;
        this.largeShapes = largeShapes;
    }

    /**
     * Copies a section of a loaded chunk. Server thread; loads nothing. Above and below the world it is air, as in
     * vanilla.
     *
     * @param sectionY the section's coordinate, not its index in the chunk
     */
    public static TerrainSection capture(ServerLevel level, LevelChunk chunk, int sectionY) {
        TerrainCapture capture = TerrainCapture.of(level, chunk);
        int sectionX = chunk.getPos().x();
        int sectionZ = chunk.getPos().z();

        // A debug world's blocks are not in its sections.
        if (level.isDebug()) {
            return capture.section(sectionX, sectionY, sectionZ);
        }

        int index = chunk.getSectionIndexFromSectionY(sectionY);
        boolean outside = index < 0 || index >= chunk.getSections().length;
        if (outside || chunk.getSection(index).hasOnlyAir()) {
            return air(sectionX, sectionY, sectionZ);
        }
        return capture.section(sectionX, sectionY, sectionZ, chunk.getSection(index).getStates());
    }

    /** A section of air, such as one above or below the world. */
    public static TerrainSection air(int sectionX, int sectionY, int sectionZ) {
        return new TerrainSection(sectionX, sectionY, sectionZ, AIR_PAGES);
    }

    /** @param block valid at every position of the section */
    static TerrainSection uniform(int sectionX, int sectionY, int sectionZ, TerrainBlock block) {
        TerrainPage[] pages = new TerrainPage[PAGES];
        Arrays.fill(pages, TerrainPage.uniform(block));
        return new TerrainSection(sectionX, sectionY, sectionZ, pages);
    }

    /** Asks {@code blocks} once for each position, in its absolute block coordinates. */
    static TerrainSection fill(int sectionX, int sectionY, int sectionZ, BlockSource blocks) {
        return fillPages(sectionX, sectionY, sectionZ, (minX, minY, minZ, pageBlocks) -> {
            for (int y = minY; y < minY + TerrainPage.SIZE; y++) {
                for (int z = minZ; z < minZ + TerrainPage.SIZE; z++) {
                    for (int x = minX; x < minX + TerrainPage.SIZE; x++) {
                        pageBlocks[TerrainPage.position(x, y, z)] = blocks.block(x, y, z);
                    }
                }
            }
        });
    }

    /** Asks {@code source} once for each page. */
    static TerrainSection fillPages(int sectionX, int sectionY, int sectionZ, PageSource source) {
        TerrainPage[] pages = new TerrainPage[PAGES];
        TerrainBlock[] pageBlocks = new TerrainBlock[TerrainPage.BLOCKS];
        TerrainPage uniform = TerrainPage.AIR;
        for (int page = 0; page < PAGES; page++) {
            int minX = SectionPos.sectionToBlockCoord(sectionX) + page % PAGES_PER_AXIS * TerrainPage.SIZE;
            int minZ = SectionPos.sectionToBlockCoord(sectionZ)
                    + page / PAGES_PER_AXIS % PAGES_PER_AXIS * TerrainPage.SIZE;
            int minY = SectionPos.sectionToBlockCoord(sectionY)
                    + page / (PAGES_PER_AXIS * PAGES_PER_AXIS) * TerrainPage.SIZE;
            source.read(minX, minY, minZ, pageBlocks);

            // Most pages underground are the same stone as the one before.
            pages[page] = TerrainPage.of(pageBlocks, uniform);
            if (pages[page].isUniform()) {
                uniform = pages[page];
            }
        }
        return new TerrainSection(sectionX, sectionY, sectionZ, pages);
    }

    public int sectionX() {
        return this.sectionX;
    }

    public int sectionY() {
        return this.sectionY;
    }

    public int sectionZ() {
        return this.sectionZ;
    }

    /** Vanilla's id of the block state at absolute block coordinates, which must lie in this section. */
    public int stateId(int blockX, int blockY, int blockZ) {
        return this.block(blockX, blockY, blockZ).stateId();
    }

    /** The block at absolute block coordinates, which must lie in this section. */
    public TerrainBlock block(int blockX, int blockY, int blockZ) {
        return this.pages[this.pageIndex(blockX, blockY, blockZ)].block(TerrainPage.position(blockX, blockY, blockZ));
    }

    /**
     * This section with another block at absolute block coordinates, which must lie in it, or this very section if that
     * block is there already.
     *
     * @param block captured for this position
     */
    public TerrainSection withBlock(int blockX, int blockY, int blockZ, TerrainBlock block) {
        int page = this.pageIndex(blockX, blockY, blockZ);
        int position = TerrainPage.position(blockX, blockY, blockZ);
        if (this.pages[page].block(position).equals(block)) {
            return this;
        }

        TerrainPage[] edited = this.pages.clone();
        edited[page] = this.pages[page].with(position, block);
        return new TerrainSection(this.sectionX, this.sectionY, this.sectionZ, edited);
    }

    /** Whether no entity collides with anything in it. */
    public boolean isCollisionFree() {
        return this.collisionFree;
    }

    /** Whether any of its shapes {@linkplain CollisionShape#isLarge reaches out of its block}. */
    boolean hasLargeShapes() {
        return this.largeShapes;
    }

    /** The page with the block at absolute block coordinates. For tests, which check what sections share. */
    TerrainPage page(int blockX, int blockY, int blockZ) {
        return this.pages[this.pageIndex(blockX, blockY, blockZ)];
    }

    private int pageIndex(int blockX, int blockY, int blockZ) {
        if (SectionPos.blockToSectionCoord(blockX) != this.sectionX
                || SectionPos.blockToSectionCoord(blockY) != this.sectionY
                || SectionPos.blockToSectionCoord(blockZ) != this.sectionZ) {
            throw new IllegalArgumentException("Block " + blockX + " " + blockY + " " + blockZ + " is not in section "
                    + this.sectionX + " " + this.sectionY + " " + this.sectionZ);
        }

        int pageX = SectionPos.sectionRelative(blockX) / TerrainPage.SIZE;
        int pageY = SectionPos.sectionRelative(blockY) / TerrainPage.SIZE;
        int pageZ = SectionPos.sectionRelative(blockZ) / TerrainPage.SIZE;
        return (pageY * PAGES_PER_AXIS + pageZ) * PAGES_PER_AXIS + pageX;
    }

    /** What a section is filled from. */
    @FunctionalInterface
    interface BlockSource {
        TerrainBlock block(int blockX, int blockY, int blockZ);
    }

    /** What a section is filled from a page at a time. */
    @FunctionalInterface
    interface PageSource {
        /**
         * Sets every element of {@code blocks}, which is ordered by {@link TerrainPage#position}. The coordinates are
         * those of the page's lowest block.
         */
        void read(int minX, int minY, int minZ, TerrainBlock[] blocks);
    }
}
