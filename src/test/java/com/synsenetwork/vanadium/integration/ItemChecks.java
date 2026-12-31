package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.concurrent.Interactions;
import com.synsenetwork.vanadium.live.LiveServer;
import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.tick.WorkerPool;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.zombie.Zombie;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.gamerules.GameRules;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CyclicBarrier;
import java.util.function.IntConsumer;

import static com.synsenetwork.vanadium.live.Checks.check;
import static com.synsenetwork.vanadium.live.Threads.await;

/** Items in the entity wave: stacks merging into each other and mobs taking them never duplicate or lose items. */
final class ItemChecks {
    private static final int WORKERS = 3;

    /** Those of a wave: the workers and the caller. */
    private static final int THREADS = WORKERS + 1;
    private static final int MERGES = 16;
    private static final int PICKUPS = 8;
    private static final Method MERGE = Reflection.method(ItemEntity.class, "tryToMerge", ItemEntity.class);

    private final ServerLevel level;
    private final Interactions interactions = LiveServer.vanadium().interactions();

    ItemChecks(ServerLevel level) {
        this.level = level;
    }

    void run() {
        long unprotected = this.interactions.unprotectedWrites();
        try (WorkerPool pool = new WorkerPool(WORKERS)) {
            for (int i = 0; i < MERGES; i++) {
                this.checkMerges(pool);
            }
            for (int i = 0; i < PICKUPS; i++) {
                this.checkOneMobTakesAnItem(pool);
            }
        }
        check(this.interactions.unprotectedWrites() == unprotected, "an item interaction ran unprotected");
        System.out.println("ITEM_MERGE_PICKUP_CHECKS_PASSED merges=" + MERGES + " pickups=" + PICKUPS);
    }

    /** Every stack's tick merges with both neighbours while they do the same in reverse. */
    private void checkMerges(WorkerPool pool) {
        List<ItemEntity> items = new ArrayList<>();
        for (int i = 0; i < 32; i++) {
            items.add(new ItemEntity(this.level, 0, 100, 0, new ItemStack(Items.STONE, 16)));
        }
        this.wave(pool, items, i -> {
            ItemEntity item = items.get(i);
            for (int round = 0; round < 8; round++) {
                Reflection.call(MERGE, item, items.get((i + 1) % items.size()));
                Reflection.call(MERGE, item, items.get((i + items.size() - 1) % items.size()));
            }
        });

        List<ItemEntity> left = items.stream().filter(item -> !item.isRemoved()).toList();
        int total = left.stream().mapToInt(item -> item.getItem().getCount()).sum();
        check(total == 512, "concurrent merges changed the total: " + total);
        check(left.stream().mapToInt(item -> item.getItem().getCount()).allMatch(count -> count >= 1 && count <= 64),
                "a merge overflowed or emptied a stack");
        check(left.size() < items.size(), "nothing merged");
    }

    /** Ticks the entities in one wave, each with the body for its index. The first ones begin at the same time. */
    private void wave(WorkerPool pool, List<? extends Entity> entities, IntConsumer body) {
        CyclicBarrier start = new CyclicBarrier(THREADS);
        List<Runnable> tasks = new ArrayList<>();
        for (int i = 0; i < entities.size(); i++) {
            int index = i;
            tasks.add(() -> this.interactions.tick(entities.get(index), _ -> {
                if (index < THREADS) {
                    await(start);
                }
                body.accept(index);
            }));
        }
        this.interactions.runWave(() -> pool.runWave(tasks));
    }

    /** Six mobs reach for one sword in the same tick: one gets it. */
    private void checkOneMobTakesAnItem(WorkerPool pool) {
        check(this.level.getGameRules().get(GameRules.MOB_GRIEFING), "fixture world must allow mob griefing");
        ItemEntity sword = new ItemEntity(this.level, 0.5, 120, 0.5, new ItemStack(Items.IRON_SWORD));
        sword.setNoGravity(true);
        sword.setNoPickUpDelay();
        check(this.level.addFreshEntity(sword), "item was not added");
        try {
            List<Zombie> mobs = new ArrayList<>();
            for (int i = 0; i < 6; i++) {
                Zombie mob = Objects.requireNonNull(
                        EntityTypes.ZOMBIE.create(this.level, EntitySpawnReason.COMMAND));
                mob.setPos(0.5, 120, 0.5);
                mob.setNoGravity(true);
                mob.setCanPickUpLoot(true);
                mobs.add(mob);
            }
            this.wave(pool, mobs, i -> mobs.get(i).aiStep());

            long holders = mobs.stream().filter(mob -> mob.getMainHandItem().is(Items.IRON_SWORD)).count();
            check(holders == 1 && sword.isRemoved(),
                    holders + " mobs took one sword (removed=" + sword.isRemoved() + ")");
        } finally {
            if (!sword.isRemoved()) {
                sword.discard();
            }
        }
    }
}
