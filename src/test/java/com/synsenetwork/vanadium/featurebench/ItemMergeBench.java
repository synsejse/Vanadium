package com.synsenetwork.vanadium.featurebench;

import com.synsenetwork.vanadium.concurrent.EntityOwnership;
import com.synsenetwork.vanadium.concurrent.ForeignWrite;
import com.synsenetwork.vanadium.live.LiveServer;
import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.tick.WorkerPool;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

import java.io.IOException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

import static com.synsenetwork.vanadium.live.Checks.check;

/** What item merges pay for being safe on several threads. */
final class ItemMergeBench {
    private static final Method TRY_TO_MERGE = Reflection.method(ItemEntity.class, "tryToMerge", ItemEntity.class);

    /** How often an item tries to merge in one tick. */
    private static final int MERGES = 128;

    private final ServerLevel level;
    private final WorkerPool pool;
    private final PairedMeasurements measurements;
    private final EntityOwnership ownership = LiveServer.vanadium().ownership();

    /** Whether the items tick in a wave. */
    private boolean parallel;

    ItemMergeBench(ServerLevel level, WorkerPool pool, PairedMeasurements measurements) {
        this.level = level;
        this.pool = pool;
        this.measurements = measurements;
    }

    /**
     * Item stacks lying together each try to merge with the other in the same tick (the pairwise case
     * {@code ItemEntityMixin} protects). On: one flat entity wave on the pool, every merge inside its pair scope (both
     * owners' locks, then the recheck). Off: the same ticks serially on the caller, outside any wave, as with
     * {@code enabled = false}. Nonmatching stacks keep every merge attempt repeatable without removals.
     */
    void items() throws IOException {
        for (int pairs : new int[]{1, 32}) {
            List<Runnable> ticks = new ArrayList<>();
            for (int i = 0; i < pairs; i++) {
                ItemEntity stone = new ItemEntity(this.level, i * 64, 100, 0, new ItemStack(Items.STONE, 16));
                ItemEntity dirt = new ItemEntity(this.level, i * 64, 100, 0, new ItemStack(Items.DIRT, 16));
                ticks.add(() -> this.merge(stone, dirt));
                ticks.add(() -> this.merge(dirt, stone));
            }

            Runnable wave = () -> this.pool.runWave(ticks);
            String name = "item-merge-" + pairs + "-pairs";
            this.checkRoutes(name, ticks, wave);
            this.measurements.compare(name, on -> this.parallel = on, () -> {
                if (this.parallel) {
                    this.ownership.runWave(wave);
                } else {
                    runSerially(ticks);
                }
            });
            check(!this.ownership.isActive(), name + " left the entity wave active");
        }
    }

    /** An item's tick. */
    private void merge(ItemEntity item, ItemEntity other) {
        this.ownership.tick(item, _ -> {
            for (int i = 0; i < MERGES; i++) {
                Reflection.call(TRY_TO_MERGE, item, other);
            }
        });
    }

    /** Each arm's route: the wave takes a pair scope for every merge attempt, the serial ticks none. */
    private void checkRoutes(String name, List<Runnable> ticks, Runnable wave) {
        this.ownership.takeCounts();
        this.ownership.runWave(wave);
        long scoped = this.ownership.takeCounts().get(ForeignWrite.PAIR);
        runSerially(ticks);
        long serial = this.ownership.takeCounts().get(ForeignWrite.PAIR);
        int merges = ticks.size() * MERGES;
        check(scoped == merges && serial == 0, name + ": " + merges + " merges took " + scoped
                + " pair scopes in the wave and " + serial + " serially");
    }

    private static void runSerially(List<Runnable> ticks) {
        for (Runnable tick : ticks) {
            tick.run();
        }
    }
}
