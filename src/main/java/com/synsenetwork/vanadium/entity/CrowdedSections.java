package com.synsenetwork.vanadium.entity;

import com.synsenetwork.vanadium.config.DeveloperProperties;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntitySection;

import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.LongFunction;
import java.util.function.LongSupplier;

/**
 * Which sections of one entity section storage are indexed by a {@link CrowdGrid}. Sections reaching {@link #THRESHOLD}
 * entities queue themselves on add; {@link #refresh} builds their grids. It runs on the server thread after the level's
 * ticks ({@code PersistentEntitySectionManager.tick}), when no box is being written: a grid built while an entity wrote
 * its box unprotected by the grid could miss that write. A grid is dropped, from any thread, when its section falls
 * below half the threshold, at {@link #refresh} when its section left the storage or a write ran unprotected (it is
 * rebuilt then), and at {@link #clear}, while indexing is disabled.
 *
 * <p>Storages nobody refreshes (the client's) never queue anything.
 */
public final class CrowdedSections<T extends EntityAccess> {
    /** Entities in a section before its box queries go through cells. */
    public static final int THRESHOLD =
            (int) DeveloperProperties.integer("vanadium.crowdedSectionEntities", 24, 2, 4096);

    private final Queue<SectionCrowd<T>> queue = new ConcurrentLinkedQueue<>();
    private volatile boolean armed;

    /** The server thread's. */
    private final List<SectionCrowd<T>> indexed = new ArrayList<>();

    /** Any thread: the section of {@code crowd} has got an entity and has no grid. */
    void offer(SectionCrowd<T> crowd) {
        if (this.armed && crowd.section.size() >= THRESHOLD && crowd.queued.compareAndSet(false, true)) {
            this.queue.add(crowd);
        }
    }

    /**
     * Server thread, with no box writes in flight.
     *
     * @param unprotectedWrites how many entity writes have run without their owner's lock
     * @param sections looks a key up in the storage, to skip sections that were removed from it
     */
    public void refresh(LongSupplier unprotectedWrites, LongFunction<EntitySection<T>> sections) {
        this.armed = true;

        int kept = 0;
        for (SectionCrowd<T> crowd : this.indexed) {
            CrowdGrid<T> grid = crowd.grid();
            if (grid == null) {
                continue;
            }

            boolean stored = sections.apply(crowd.key) == crowd.section;
            if (!stored || grid.isOutdated()) {
                crowd.drop(grid);
                if (!stored || !crowd.build(unprotectedWrites)) {
                    continue;
                }
            }
            this.indexed.set(kept++, crowd);
        }
        this.indexed.subList(kept, this.indexed.size()).clear();

        for (SectionCrowd<T> crowd = this.queue.poll(); crowd != null; crowd = this.queue.poll()) {
            crowd.queued.set(false);
            if (crowd.grid() == null && sections.apply(crowd.key) == crowd.section && crowd.build(unprotectedWrites)) {
                this.indexed.add(crowd);
            }
        }
    }

    /** Drops every grid, and has none built until the next {@link #refresh}. Server thread, as that. */
    public void clear() {
        this.armed = false;

        for (SectionCrowd<T> crowd : this.indexed) {
            CrowdGrid<T> grid = crowd.grid();
            if (grid != null) {
                crowd.drop(grid);
            }
        }
        this.indexed.clear();

        for (SectionCrowd<T> crowd = this.queue.poll(); crowd != null; crowd = this.queue.poll()) {
            crowd.queued.set(false);
        }
    }
}
