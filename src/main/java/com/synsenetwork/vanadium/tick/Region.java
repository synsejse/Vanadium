package com.synsenetwork.vanadium.tick;

import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * A rectangle of chunks planned for a stage's waves; its tasks run serially in enqueue order. Regions are pooled by
 * their {@link RegionGrid}, which replans them as the work moves. Coordinates are chunk coordinates, inclusive.
 */
public final class Region implements Runnable {
    /** The tile that holds the rectangle, null until the first plan. */
    RegionGrid.@Nullable Tile tile;
    int minX;
    int minZ;
    int maxX;
    int maxZ;

    final List<Runnable> tasks = new ArrayList<>();

    /** Tasks when the plan was made; fallback ordering before region costs are measured. */
    int weight;

    /** Estimated work in nanoseconds from chunk history; orders regions longest-first on replan. */
    long costNanos;

    /** This region's latest run time while {@link RegionGrid#recordWave} updates its chunks. */
    long measuredNanos;

    Region() {
    }

    public int taskCount() {
        return this.tasks.size();
    }

    @Override
    public void run() {
        for (Runnable task : this.tasks) {
            task.run();
        }
    }

    /** Detailed diagnostics only; the normal tick loop does not invoke a per-task observer. */
    public void run(Consumer<Runnable> beforeTask) {
        for (Runnable task : this.tasks) {
            beforeTask.accept(task);
            task.run();
        }
    }

    @Override
    public String toString() {
        String world = this.tile != null ? this.tile.world.name : "";
        String chunks = "chunks (" + this.minX + "," + this.minZ + ")..(" + this.maxX + "," + this.maxZ + ")";
        return world.isEmpty() ? chunks : world + " " + chunks;
    }
}
