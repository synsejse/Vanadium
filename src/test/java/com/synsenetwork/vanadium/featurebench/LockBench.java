package com.synsenetwork.vanadium.featurebench;

import com.synsenetwork.vanadium.concurrent.Interactions;
import com.synsenetwork.vanadium.live.LiveServer;
import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.tick.WorkerPool;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.redstone.CollectingNeighborUpdater;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

import static com.synsenetwork.vanadium.live.Checks.check;

/** What item merges and neighbour updates pay for being safe on several threads. */
final class LockBench {
    private static final Method TRY_TO_MERGE = Reflection.method(ItemEntity.class, "tryToMerge", ItemEntity.class);

    private static final Method ADD_AND_RUN = Reflection.method(CollectingNeighborUpdater.class, "addAndRun",
            BlockPos.class, CollectingNeighborUpdater.NeighborUpdates.class);

    private static final Field ADDED_THIS_LAYER = Reflection.field(CollectingNeighborUpdater.class, "addedThisLayer");

    /** How often an item tries to merge in one tick. */
    private static final int MERGES = 128;

    /** The last update of a cascade. */
    private static final class Leaf implements CollectingNeighborUpdater.NeighborUpdates {
        private long completed;

        @Override
        public boolean runNext(Level level) {
            this.completed++;
            return false;
        }

        @Override
        public void forEachUpdatedPos(Consumer<BlockPos> output) {
        }
    }

    /** An update that leads to so many others, all in one layer. */
    private record Root(CollectingNeighborUpdater updater, Leaf leaf, int width)
            implements CollectingNeighborUpdater.NeighborUpdates {
        @Override
        public boolean runNext(Level level) {
            for (int i = 0; i < this.width; i++) {
                Reflection.call(ADD_AND_RUN, this.updater, BlockPos.ZERO, this.leaf);
            }
            return false;
        }

        @Override
        public void forEachUpdatedPos(Consumer<BlockPos> output) {
        }
    }

    private final ServerLevel level;
    private final WorkerPool pool;
    private final Measurements measurements;
    private final Interactions interactions = LiveServer.vanadium().interactions();

    /** Whether the items tick in a wave. */
    private boolean parallel;

    LockBench(ServerLevel level, WorkerPool pool, Measurements measurements) {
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

            LongSupplier wave = () -> this.pool.runWave(ticks);
            String name = "item-merge-" + pairs + "-pairs";
            this.checkRoutes(name, ticks, wave);
            this.measurements.compare(name, on -> this.parallel = on, () -> {
                if (this.parallel) {
                    this.interactions.runWave(wave);
                } else {
                    runSerially(ticks);
                }
            });
            check(!this.interactions.isActive(), name + " left the entity wave active");
        }
    }

    /** An item's tick. */
    private void merge(ItemEntity item, ItemEntity other) {
        this.interactions.tick(item, _ -> {
            for (int i = 0; i < MERGES; i++) {
                Reflection.call(TRY_TO_MERGE, item, other);
            }
        });
    }

    /** Each arm's route: the wave takes a pair scope for every merge attempt, the serial ticks none. */
    private void checkRoutes(String name, List<Runnable> ticks, LongSupplier wave) {
        this.interactions.takeCounts();
        this.interactions.runWave(wave);
        long scoped = this.interactions.takeCounts().get(Interactions.Write.PAIR);
        runSerially(ticks);
        long serial = this.interactions.takeCounts().get(Interactions.Write.PAIR);
        int merges = ticks.size() * MERGES;
        check(scoped == merges && serial == 0, name + ": " + merges + " merges took " + scoped
                + " pair scopes in the wave and " + serial + " serially");
    }

    private static void runSerially(List<Runnable> ticks) {
        for (Runnable tick : ticks) {
            tick.run();
        }
    }

    /**
     * An update leads to a layer of others. On: the updater collects them in vanilla's plain list, which is enough
     * because each thread has an updater of its own ({@code CollectingNeighborUpdaterMixin}). Off: in a list that
     * several threads could share.
     */
    void neighbors() throws IOException {
        for (int width : new int[]{6, 256}) {
            CollectingNeighborUpdater updater = new CollectingNeighborUpdater(this.level, 10_000);
            List<CollectingNeighborUpdater.NeighborUpdates> plain = new ArrayList<>();
            List<CollectingNeighborUpdater.NeighborUpdates> shared = new CopyOnWriteArrayList<>();
            Leaf leaf = new Leaf();
            Root root = new Root(updater, leaf, width);
            this.measurements.compare("neighbor-queue-width-" + width,
                    on -> Reflection.set(ADDED_THIS_LAYER, updater, on ? plain : shared),
                    () -> Reflection.call(ADD_AND_RUN, updater, BlockPos.ZERO, root));
            this.measurements.keep(leaf);
        }
    }
}
