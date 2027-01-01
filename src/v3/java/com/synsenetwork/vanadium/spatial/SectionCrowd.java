package com.synsenetwork.vanadium.spatial;

import net.minecraft.util.AbortableIterationConsumer;
import net.minecraft.util.ClassInstanceMultiMap;
import net.minecraft.util.Continuation;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.phys.AABB;
import org.jspecify.annotations.Nullable;

/**
 * Decides when an entity section has a {@link CrowdGrid}: from {@link #CROWDED} entities on, until fewer than
 * {@link #SPARSE} are left. Vanilla's list stays the authority, and answers whatever the grid doesn't. Created with its
 * section. Server thread, like the section.
 */
public final class SectionCrowd<T extends EntityAccess> {
    /**
     * Entities in a section before its box queries go through cells. Among 32 stand-ins for animals a query for a mob's
     * own box took half as long as vanilla's scan, and one for a block around it about as long. Among 64 both were at
     * least twice as fast (E5-2699 v3, Java 25, ZGC, 2027-01-01, outside of a server).
     */
    public static final int CROWDED = 32;

    /** Well below the other, so that a few entities on a border don't build a grid again and again. */
    public static final int SPARSE = CROWDED / 2;

    /** Vanilla's own list of a class with fewer entities is as cheap to scan. */
    private static final int MIN_OF_CLASS = 8;

    /** The section's own. */
    private final ClassInstanceMultiMap<T> entities;

    private @Nullable CrowdGrid<T> grid;

    public SectionCrowd(ClassInstanceMultiMap<T> entities) {
        this.entities = entities;
    }

    /** After the section has listed the entity. */
    public void added(T entity) {
        CrowdGrid<T> grid = this.grid;
        if (grid == null) {
            if (this.entities.size() >= CROWDED) {
                this.grid = CrowdGrid.of(this.entities, entity.blockPosition());
            }
        } else if (!grid.add(entity)) {
            this.drop(grid);
        }
    }

    /** After the section has taken the entity from its list. */
    public void removed(T entity) {
        CrowdGrid<T> grid = this.grid;
        if (grid == null) {
            return;
        }

        grid.remove(entity);
        // A query that is under way still needs to hear of moves.
        if (this.entities.size() < SPARSE && !grid.isBeingRead()) {
            this.drop(grid);
        }
    }

    private void drop(CrowdGrid<T> grid) {
        grid.releaseMembers();
        this.grid = null;
    }

    /** Vanilla's query of the section for a box, or null if vanilla has to scan its list. */
    public @Nullable Continuation query(AABB box, AbortableIterationConsumer<T> consumer) {
        CrowdGrid<T> grid = this.grid;
        return grid == null ? null : grid.query(null, box, consumer);
    }

    /** As the other, for entities of a type. */
    public <U extends T> @Nullable Continuation query(EntityTypeTest<T, U> type, AABB box,
                                                      AbortableIterationConsumer<? super U> consumer) {
        CrowdGrid<T> grid = this.grid;
        // Vanilla's lookup of the class also refuses one that the section can't have.
        if (grid == null || this.entities.find(type.getBaseClass()).size() < MIN_OF_CLASS) {
            return null;
        }
        return grid.query(type, box, consumer);
    }

    /** For tests. */
    public boolean hasGrid() {
        return this.grid != null;
    }
}
