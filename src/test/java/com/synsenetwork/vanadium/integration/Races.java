package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.concurrent.Interactions;
import com.synsenetwork.vanadium.live.LiveServer;
import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.live.Threads;
import com.synsenetwork.vanadium.tick.WorkerPool;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.goal.Goal;
import net.minecraft.world.entity.ai.goal.GoalSelector;
import net.minecraft.world.entity.ai.goal.WrappedGoal;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import org.jspecify.annotations.Nullable;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.function.IntPredicate;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Rounds in which {@link #RACERS} ticks of one entity wave do something in the same instant, each on its own thread. A
 * round tells whether everything is there exactly once afterwards. Checks of the entity wave itself run single waves.
 */
final class Races {
    static final int RACERS = 4;
    static final BlockPos ORIGIN = new BlockPos(8, 150, 8);
    static final AABB AREA = new AABB(ORIGIN).inflate(6);
    private static final int ROUNDS = 400;
    private static final long BUSY_NANOS = 50_000;
    private static final Field GOAL_SELECTOR = Reflection.field(Mob.class, "goalSelector");

    /** A barrier alone wakes the threads microseconds apart, longer than most of what they race for takes. */
    private static final class StartingLine {
        private final int racers;
        private final CyclicBarrier arrived;
        private final AtomicInteger awake = new AtomicInteger();

        StartingLine(int racers) {
            this.racers = racers;
            this.arrived = new CyclicBarrier(racers);
        }

        void await() {
            Threads.await(this.arrived);
            this.awake.incrementAndGet();
            while (this.awake.get() < this.racers) {
                Thread.onSpinWait();
            }
        }
    }

    private final ServerLevel level;
    private final Interactions interactions = LiveServer.vanadium().interactions();

    /** In how many rounds of each race something was wrong. */
    private final Map<String, Integer> broken = new LinkedHashMap<>();

    /** Null outside {@link #run}. */
    private @Nullable WorkerPool pool;

    /** Whether one of the round's ticks threw something, which the wave logs and leaves behind. */
    private volatile boolean failed;

    Races(ServerLevel level) {
        this.level = level;
    }

    /** Runs the races, and fails if in any of them something was duplicated, lost or written unprotected. */
    void run(Runnable races) {
        long unprotected = this.interactions.unprotectedWrites();
        // Elsewhere a round would find nothing of what it did.
        Fixtures.withTickingChunk(this.level, ORIGIN, () -> {
            try (WorkerPool pool = new WorkerPool(RACERS - 1)) {
                this.pool = pool;
                races.run();
            } finally {
                this.pool = null;
            }
        });
        check(this.broken.isEmpty(), "ticks racing for one thing duplicated or lost something: " + this.broken);
        check(this.interactions.unprotectedWrites() == unprotected, "a tick wrote unprotected");
    }

    void race(String name, BooleanSupplier round) {
        this.race(name, _ -> round.getAsBoolean());
    }

    /** @param round gets its number, from 0 on, and returns whether everything is there exactly once */
    void race(String name, IntPredicate round) {
        this.race(name, ROUNDS, round);
    }

    /** Where gates decide who does what when, one round is enough. */
    void raceOnce(String name, BooleanSupplier round) {
        this.race(name, 1, _ -> round.getAsBoolean());
    }

    /** Between rounds only players stay in {@link #AREA}. */
    private void race(String name, int rounds, IntPredicate round) {
        int failures = 0;
        this.clear();
        for (int i = 0; i < rounds; i++) {
            this.failed = false;
            boolean isWhole = round.test(i);
            this.clear();
            if (this.failed || !isWhole || !this.isClear()) {
                failures++;
            }
        }
        System.out.println("RACE name=" + name + " rounds=" + rounds + " broken=" + failures);
        if (failures > 0) {
            this.broken.put(name, failures);
        }
    }

    /** Ticks the racers, of which the first {@link #RACERS} begin the body together. */
    <T extends Entity> void together(List<T> racers, Consumer<T> body) {
        StartingLine start = new StartingLine(Math.min(RACERS, racers.size()));
        List<Runnable> ticks = new ArrayList<>();
        for (int i = 0; i < racers.size(); i++) {
            T racer = racers.get(i);
            boolean isAtTheLine = i < RACERS;
            ticks.add(this.tick(racer, () -> {
                if (isAtTheLine) {
                    start.await();
                }
                body.accept(racer);
            }));
        }
        this.wave(ticks);
    }

    /** An entity wave. No more than {@link #RACERS} of its tasks, mostly a {@link #tick} each, may wait for others. */
    void wave(List<Runnable> tasks) {
        WorkerPool pool = Objects.requireNonNull(this.pool, "races only happen in run()");
        this.interactions.runWave(() -> pool.runWave(tasks));
    }

    Runnable tick(Entity entity, Runnable body) {
        return () -> this.interactions.tick(entity, _ -> {
            try {
                body.run();
            } catch (Throwable failure) {
                this.failed = true;
                throw failure;
            }
        });
    }

    /**
     * Runs the body on {@link #RACERS} threads together while no entity ticks, as block entities of several regions.
     */
    void inRegions(IntConsumer body) {
        WorkerPool pool = Objects.requireNonNull(this.pool, "races only happen in run()");
        StartingLine start = new StartingLine(RACERS);
        List<Runnable> regions = new ArrayList<>();
        for (int i = 0; i < RACERS; i++) {
            int racer = i;
            regions.add(() -> {
                start.await();
                body.accept(racer);
            });
        }
        pool.runWave(regions);
    }

    <T extends Entity> List<T> racers(EntityType<T> type) {
        return this.racers(type, RACERS);
    }

    /** They aren't added to the level: they only run what a round calls. */
    <T extends Entity> List<T> racers(EntityType<T> type, int count) {
        List<T> racers = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            racers.add(this.create(type));
        }
        return racers;
    }

    /** The racers with some more behind them. */
    @SafeVarargs
    static <T extends Entity> List<T> with(List<? extends T> racers, T... others) {
        List<T> all = new ArrayList<>(racers);
        for (T other : others) {
            all.add(other);
        }
        return all;
    }

    <T extends Entity> T create(EntityType<T> type) {
        T entity = Objects.requireNonNull(type.create(this.level, EntitySpawnReason.COMMAND));
        entity.setPos(ORIGIN.getX() + 0.5, ORIGIN.getY(), ORIGIN.getZ() + 0.5);
        return entity;
    }

    Goal goal(Mob mob, String name) {
        GoalSelector selector = Reflection.get(GOAL_SELECTOR, mob);
        for (WrappedGoal wrapped : selector.getAvailableGoals()) {
            if (wrapped.getGoal().getClass().getSimpleName().equals(name)) {
                return wrapped.getGoal();
            }
        }
        throw new AssertionError(mob + " has no " + name);
    }

    Map<Mob, Goal> goals(List<? extends Mob> mobs, String name) {
        Map<Mob, Goal> goals = new HashMap<>();
        for (Mob mob : mobs) {
            goals.put(mob, this.goal(mob, name));
        }
        return goals;
    }

    void place(BlockPos pos, Block block) {
        this.place(pos, block.defaultBlockState());
    }

    /** Sets a block that no neighbour reacts to. */
    void place(BlockPos pos, BlockState state) {
        this.level.setBlock(pos, state, Block.UPDATE_CLIENTS);
    }

    /** How many items lie around. */
    int dropped() {
        int count = 0;
        for (ItemEntity item : this.level.getEntitiesOfClass(ItemEntity.class, AREA)) {
            count += item.getItem().getCount();
        }
        return count;
    }

    int dropped(Item kind) {
        int count = 0;
        for (ItemEntity item : this.level.getEntitiesOfClass(ItemEntity.class, AREA)) {
            if (item.getItem().is(kind)) {
                count += item.getItem().getCount();
            }
        }
        return count;
    }

    /** The rest of a tick for which others wait. */
    void busy() {
        long end = System.nanoTime() + BUSY_NANOS;
        while (System.nanoTime() < end) {
            Thread.onSpinWait();
        }
    }

    private void clear() {
        for (BlockPos pos : BlockPos.betweenClosed(ORIGIN.offset(-3, -2, -3), ORIGIN.offset(3, 4, 3))) {
            if (!this.level.getBlockState(pos).isAir()) {
                this.level.setBlock(pos, Blocks.AIR.defaultBlockState(),
                        Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
            }
        }
        for (Entity entity : this.level.getEntitiesOfClass(Entity.class, AREA, any -> !(any instanceof Player))) {
            entity.discard();
        }
    }

    /**
     * Whether everything has left completely: what is in no section any more couldn't be discarded, and what is gone
     * must not tick.
     */
    private boolean isClear() {
        for (Entity entity : this.level.getAllEntities()) {
            if (!(entity instanceof Player) && entity.getBoundingBox().intersects(AREA)) {
                return false;
            }
        }
        return this.level.getChunkSource().chunkMap.entityMap.values().stream()
                .noneMatch(tracked -> tracked.entity.isRemoved())
                && this.level.entityTickList.active.values().stream().noneMatch(Entity::isRemoved);
    }
}
