package com.synsenetwork.vanadium.entity;

import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntitySection;
import org.jspecify.annotations.Nullable;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;

/** One entity section's link to its storage's {@link CrowdGrids}, and its grid; created with the section. */
public final class CrowdSlot<T extends EntityAccess> {
    final EntitySection<T> section;
    final long key;
    private final CrowdGrids<T> crowds;

    /** Whether it waits in its storage's queue for a grid. */
    final AtomicBoolean queued = new AtomicBoolean();

    /** Published at refresh; null before that and once it is dropped. */
    private volatile @Nullable CrowdGrid<T> grid;

    public CrowdSlot(EntitySection<T> section, long key, CrowdGrids<T> crowds) {
        this.section = section;
        this.key = key;
        this.crowds = crowds;
    }

    /** While the section is indexed. Adds and removes hold its monitor. */
    public @Nullable CrowdGrid<T> grid() {
        return this.grid;
    }

    /** After an add to the section while it has no grid. */
    public void offer() {
        if (this.grid == null) {
            this.crowds.offer(this);
        }
    }

    /** After a removal under {@code grid}'s monitor: drops the grid when the section emptied out. */
    public void removedLocked(CrowdGrid<T> grid) {
        if (this.section.size() < CrowdGrids.THRESHOLD / 2) {
            grid.dropLocked();
            if (this.grid == grid) {
                this.grid = null;
            }
        }
    }

    void drop(CrowdGrid<T> grid) {
        synchronized (grid) {
            grid.dropLocked();
        }
        if (this.grid == grid) {
            this.grid = null;
        }
    }

    /** Server thread, with no box writes in flight. Returns whether the section has a grid. */
    boolean build(LongSupplier unprotectedWrites) {
        if (this.section.size() < CrowdGrids.THRESHOLD) {
            return false;
        }

        CrowdGrid<T> grid = new CrowdGrid<>(this.key, unprotectedWrites);
        synchronized (grid) {
            this.section.getEntities().forEach(grid::addLocked);
        }
        if (grid.isDead()) {
            return false;
        }

        this.grid = grid;
        return true;
    }
}
