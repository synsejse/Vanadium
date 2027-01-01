package com.synsenetwork.vanadium.column;

import com.synsenetwork.vanadium.publication.Image;
import com.synsenetwork.vanadium.publication.Kind;
import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.publication.Publications;
import com.synsenetwork.vanadium.publication.PublishResult;
import com.synsenetwork.vanadium.publication.Publisher;
import com.synsenetwork.vanadium.publication.Slot;
import com.synsenetwork.vanadium.publication.SlotKey;
import com.synsenetwork.vanadium.publication.Slots;
import com.synsenetwork.vanadium.terrain.TerrainBlock;
import com.synsenetwork.vanadium.terrain.TerrainSection;
import it.unimi.dsi.fastutil.ints.IntIterator;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.ints.IntSet;
import it.unimi.dsi.fastutil.ints.IntSets;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.ChunkPos;
import org.jspecify.annotations.Nullable;

import java.util.List;

/**
 * The slots of one dimension's columns and their captured sections. Any thread {@linkplain #read reads} them; the rest
 * is the host's, and nobody else publishes these kinds. Knows nothing of a live world, so that tests need none.
 */
final class PublishedColumns {
    /** Whether a column may be read. A section counts only together with it. */
    private static final Kind<LoadedColumn> COLUMN = Kind.inMemory(10, "column");
    private static final Kind<TerrainSection> SECTION = Kind.inMemory(11, "terrain section");

    /** Only a save cut that begins meanwhile makes the host plan again, and cuts come one at a time. */
    private static final int MAX_ATTEMPTS = 16;

    /** A block captured at these block coordinates. */
    record PlacedBlock(int blockX, int blockY, int blockZ, TerrainBlock block) {
    }

    private final int dimension;
    private final Slots slots;
    private final Publisher publisher;
    private final Plan plan;

    /** The section coordinates along y of what is captured of each open column, by packed chunk position. */
    private final Long2ObjectOpenHashMap<IntOpenHashSet> captured = new Long2ObjectOpenHashMap<>();

    PublishedColumns(int dimension, Publications publications, Publisher publisher) {
        this.dimension = dimension;
        this.slots = publications.slots();
        this.publisher = publisher;
        this.plan = publications.newPlan();
    }

    /**
     * Any thread. The captured section, or null. Either way {@code reader} depends on the answer: on the column, and on
     * the section if the column is open.
     */
    @Nullable TerrainSection read(Plan reader, int sectionX, int sectionY, int sectionZ) {
        // The column first: a section that is found after an open column is not one of the column's earlier life.
        if (!reader.require(this.columnSlot(sectionX, sectionZ)).isPresent()) {
            return null;
        }
        return reader.require(this.sectionSlot(sectionX, sectionY, sectionZ)).value();
    }

    boolean isCaptured(int sectionX, int sectionY, int sectionZ) {
        IntSet sections = this.captured.get(ChunkPos.pack(sectionX, sectionZ));
        return sections != null && sections.contains(sectionY);
    }

    /** The section coordinates along y, which change with the column. */
    IntSet capturedSections(int chunkX, int chunkZ) {
        IntSet sections = this.captured.get(ChunkPos.pack(chunkX, chunkZ));
        return sections == null ? IntSets.EMPTY_SET : sections;
    }

    /** Begins a life of the column, which has no sections yet. */
    void open(int chunkX, int chunkZ) {
        if (this.captured.containsKey(ChunkPos.pack(chunkX, chunkZ))) {
            throw new IllegalStateException("column " + chunkX + " " + chunkZ + " is open");
        }

        int attempt = 0;
        do {
            this.plan.clear();
            this.plan.create(this.plan.require(this.columnSlot(chunkX, chunkZ)), new LoadedColumn(chunkX, chunkZ));
        } while (this.mustRetry(++attempt));
        this.captured.put(ChunkPos.pack(chunkX, chunkZ), new IntOpenHashSet());
    }

    /** Adds a section that wasn't captured yet to its open column. */
    void install(TerrainSection section) {
        int sectionX = section.sectionX();
        int sectionY = section.sectionY();
        int sectionZ = section.sectionZ();
        IntSet sections = this.captured.get(ChunkPos.pack(sectionX, sectionZ));
        if (sections == null || sections.contains(sectionY)) {
            throw new IllegalStateException("section " + sectionX + " " + sectionY + " " + sectionZ
                    + (sections == null ? " has no open column" : " is captured"));
        }

        int attempt = 0;
        do {
            this.plan.clear();
            this.plan.create(this.plan.require(this.sectionSlot(sectionX, sectionY, sectionZ)), section);
        } while (this.mustRetry(++attempt));
        sections.add(sectionY);
    }

    /**
     * Publishes all blocks at once, in whichever captured sections they are. A section that had them already stays the
     * same image, and plans that depend on it stay current.
     */
    void replace(List<PlacedBlock> blocks) {
        int attempt = 0;
        do {
            this.plan.clear();
            for (PlacedBlock placed : blocks) {
                int x = placed.blockX();
                int y = placed.blockY();
                int z = placed.blockZ();
                Image<TerrainSection> image = this.plan.require(this.sectionSlot(SectionPos.blockToSectionCoord(x),
                        SectionPos.blockToSectionCoord(y), SectionPos.blockToSectionCoord(z)));
                TerrainSection before = this.plan.draft(image);
                if (before == null) {
                    throw new IllegalStateException("nothing is captured at " + x + " " + y + " " + z);
                }

                TerrainSection after = before.withBlock(x, y, z, placed.block());
                if (after != before) {
                    this.plan.update(image, after);
                }
            }
        } while (this.mustRetry(++attempt));
    }

    /**
     * Ends the life of an open column. That comes first and in one step: every plan that read one of its sections fails
     * from then on, however many there are to clear away.
     */
    void close(int chunkX, int chunkZ) {
        IntSet sections = this.captured.remove(ChunkPos.pack(chunkX, chunkZ));
        if (sections == null) {
            throw new IllegalStateException("column " + chunkX + " " + chunkZ + " is not open");
        }

        this.retire(this.columnSlot(chunkX, chunkZ));
        for (IntIterator iterator = sections.iterator(); iterator.hasNext(); ) {
            this.retire(this.sectionSlot(chunkX, iterator.nextInt(), chunkZ));
        }
    }

    /** Drops the slot that readers made by asking for a column that isn't open. */
    void forgetAbsent(int chunkX, int chunkZ) {
        this.slots.forget(this.columnSlot(chunkX, chunkZ));
    }

    private void retire(Slot<?> slot) {
        int attempt = 0;
        do {
            this.plan.clear();
            this.plan.retire(this.plan.require(slot));
        } while (this.mustRetry(++attempt));
        this.slots.forget(slot);
    }

    /** Publishes the plan. True if nothing happened and it has to be made again. */
    private boolean mustRetry(int attempt) {
        if (this.publisher.publish(this.plan) == PublishResult.APPLIED) {
            // Lets go of the images.
            this.plan.clear();
            return false;
        }
        if (attempt == MAX_ATTEMPTS) {
            throw new IllegalStateException("terrain could not be published in " + MAX_ATTEMPTS + " attempts");
        }
        return true;
    }

    private Slot<LoadedColumn> columnSlot(int chunkX, int chunkZ) {
        return this.slots.slot(new SlotKey<>(this.dimension, COLUMN, ChunkPos.pack(chunkX, chunkZ)));
    }

    private Slot<TerrainSection> sectionSlot(int sectionX, int sectionY, int sectionZ) {
        return this.slots.slot(new SlotKey<>(this.dimension, SECTION, SectionPos.asLong(sectionX, sectionY, sectionZ)));
    }
}
