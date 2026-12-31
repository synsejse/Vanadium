package com.synsenetwork.vanadium.integration;

import com.google.common.base.Throwables;
import com.synsenetwork.vanadium.concurrent.InteractionAccess;
import com.synsenetwork.vanadium.concurrent.Interactions;
import com.synsenetwork.vanadium.live.LiveServer;
import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.stage.EntityStage;
import com.synsenetwork.vanadium.tick.WorkerPool;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.monster.zombie.Zombie;
import net.minecraft.world.entity.projectile.arrow.AbstractArrow;
import net.minecraft.world.entity.projectile.arrow.Arrow;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static com.synsenetwork.vanadium.live.Checks.check;
import static com.synsenetwork.vanadium.live.Threads.await;

/** Entities ticking in one wave with no isolation: what they do to each other stays whole and never deadlocks. */
final class FlatEntityChecks {
    private static final Method HIT_ENTITY =
            Reflection.method(AbstractArrow.class, "onHitEntity", EntityHitResult.class);

    private static final Method SET_IN_GROUND = Reflection.method(AbstractArrow.class, "setInGround", boolean.class);

    /** The server thread runs tasks, too: with it, four ticks run at once. */
    private static final int WORKERS = 3;
    private static final int THREADS = WORKERS + 1;

    /** So many leftover pushes are worth a parallel wave. */
    private static final int PARALLEL_DRAIN_FROM = 128;

    /** Exact audited vanilla projectiles, which tick in the flat wave. */
    private static final List<EntityType<?>> PARALLEL_PROJECTILES = List.of(
            EntityTypes.ARROW, EntityTypes.SPECTRAL_ARROW, EntityTypes.SNOWBALL, EntityTypes.EGG,
            EntityTypes.EXPERIENCE_BOTTLE, EntityTypes.LLAMA_SPIT, EntityTypes.SMALL_FIREBALL);

    private static final List<EntityType<?>> SERIAL_PROJECTILES = List.of(
            EntityTypes.ENDER_PEARL, EntityTypes.FIREWORK_ROCKET, EntityTypes.FIREBALL, EntityTypes.WITHER_SKULL,
            EntityTypes.DRAGON_FIREBALL, EntityTypes.WIND_CHARGE, EntityTypes.TRIDENT, EntityTypes.SHULKER_BULLET,
            EntityTypes.SPLASH_POTION);

    private final ServerLevel level;
    private final Interactions interactions = LiveServer.vanadium().interactions();

    FlatEntityChecks(ServerLevel level) {
        this.level = level;
    }

    void run() {
        this.interactions.takeCounts();
        long unprotected = this.interactions.unprotectedWrites();
        long skipped = this.interactions.skippedTicks();
        try (WorkerPool pool = new WorkerPool(WORKERS)) {
            this.checkPushesAreNeverLost(pool);
            this.checkLeftoverPushesApplyBeforeTheWaveReturns(pool);
            this.checkForeignDamageWaitsForTheOwner(pool);
            this.checkMutualDamage(pool);
            this.checkOwnAndSharedWrites(pool);
            this.checkParallelArrowHits(pool);
            this.checkParallelArrowPickup(pool);
            this.checkAFailedTickIsSkippedOnce(pool);
        }
        check(this.interactions.unprotectedWrites() == unprotected, "an interaction ran unprotected");
        long failed = this.interactions.skippedTicks() - skipped;
        check(failed == 3, "failed ticks were not counted: " + failed);
        check(!this.interactions.isActive(), "interaction hooks stayed active after the waves");
        this.checkSerialRules();
        System.out.println("FLAT_ENTITY_CHECKS_PASSED");
    }

    /**
     * Eight ticks push one bystander, in both ways vanilla has, and each other at once: every impulse arrives exactly
     * once.
     */
    private void checkPushesAreNeverLost(WorkerPool pool) {
        Zombie bystander = this.create(EntityTypes.ZOMBIE);
        List<Zombie> pushers = this.zombies(8);
        CyclicBarrier start = new CyclicBarrier(THREADS);
        List<Runnable> ticks = new ArrayList<>();
        for (int i = 0; i < pushers.size(); i++) {
            Zombie pusher = pushers.get(i);
            Zombie next = pushers.get((i + 1) % pushers.size());
            boolean isFirst = i < THREADS;
            ticks.add(this.tick(pusher, () -> {
                if (isFirst) {
                    await(start);
                }
                for (int round = 0; round < 100; round++) {
                    bystander.push(1, 0, 0);
                    bystander.addDeltaMovement(new Vec3(0, 1, 0));
                    next.push(0, 0, 1);
                }
                pusher.push(0, 2, 0); // Own push: applied immediately.
                check(pusher.getDeltaMovement().y == 2, "own push was deferred");
            }));
        }
        this.wave(pool, ticks);

        check(bystander.getDeltaMovement().equals(new Vec3(800, 800, 0)),
                "bystander got " + bystander.getDeltaMovement());
        for (Zombie pusher : pushers) {
            check(pusher.getDeltaMovement().equals(new Vec3(0, 2, 100)), "pusher got " + pusher.getDeltaMovement());
            check(isInboxEmpty(pusher), "an inbox was left full");
        }
        Map<Interactions.Write, Long> counts = this.interactions.takeCounts();
        check(counts.get(Interactions.Write.PUSH) == 2400 && counts.get(Interactions.Write.VELOCITY) == 0,
                "push counts: " + counts);
    }

    /**
     * Pushes on entities that do not tick in the wave (or ticked before them) are left in their inboxes. Many of them
     * apply as a parallel wave, each target owned as in its tick; either way, before the wave returns, and a removed
     * entity's push is dropped.
     */
    private void checkLeftoverPushesApplyBeforeTheWaveReturns(WorkerPool pool) {
        for (int bystanders : List.of(8, 400)) {
            List<Zombie> targets = this.zombies(bystanders);
            Zombie removed = this.create(EntityTypes.ZOMBIE);
            removed.discard();
            CyclicBarrier start = new CyclicBarrier(THREADS);
            long drainsBefore = this.interactions.parallelPushDrains();
            List<Runnable> ticks = new ArrayList<>();
            for (Zombie pusher : this.zombies(THREADS)) {
                ticks.add(this.tick(pusher, () -> {
                    await(start);
                    for (Zombie target : targets) {
                        target.push(0.5, 0, 0);
                    }
                    removed.push(1, 0, 0);
                }));
            }
            this.wave(pool, ticks);

            for (Zombie target : targets) {
                check(target.getDeltaMovement().equals(new Vec3(2, 0, 0)),
                        "a bystander got " + target.getDeltaMovement() + " of " + bystanders);
                check(isInboxEmpty(target), "a bystander's inbox was left full");
            }
            check(removed.getDeltaMovement().equals(Vec3.ZERO),
                    "a removed entity was pushed: " + removed.getDeltaMovement());
            long parallel = this.interactions.parallelPushDrains() - drainsBefore;
            check(parallel == (bystanders >= PARALLEL_DRAIN_FROM ? 1 : 0),
                    bystanders + " leftovers drained in " + parallel + " parallel rounds");
            Map<Interactions.Write, Long> counts = this.interactions.takeCounts();
            check(counts.get(Interactions.Write.PUSH) == THREADS * (bystanders + 1)
                    && counts.get(Interactions.Write.VELOCITY) == 0, "leftover push counts: " + counts);
        }
    }

    private static boolean isInboxEmpty(Entity entity) {
        return ((InteractionAccess) entity).vanadium$impulse().isEmpty();
    }

    /** Damage from another tick lands only after the victim's own tick has finished. */
    private void checkForeignDamageWaitsForTheOwner(WorkerPool pool) {
        Zombie victim = this.create(EntityTypes.ZOMBIE);
        Zombie attacker = this.create(EntityTypes.ZOMBIE);
        float full = victim.getHealth();
        CountDownLatch victimTicking = new CountDownLatch(1);
        AtomicBoolean endedUnharmed = new AtomicBoolean();
        this.wave(pool, List.of(
                this.tick(victim, () -> {
                    victimTicking.countDown();
                    Fixtures.awaitWriter(victim);
                    endedUnharmed.set(victim.getHealth() == full);
                }),
                this.tick(attacker, () -> {
                    await(victimTicking, "the victim did not tick");
                    check(victim.hurtServer(this.level, this.level.damageSources().generic(), 3),
                            "damage was rejected");
                })));
        check(endedUnharmed.get(), "damage landed in the middle of the victim's tick");
        check(victim.getHealth() == full - 3, "damage was lost: " + victim.getHealth());
        check(this.interactions.takeCounts().get(Interactions.Write.HURT) == 1,
                "damage was not a single foreign write");
    }

    /** Two ticks damaging each other at the same moment both land, without waiting on each other forever. */
    private void checkMutualDamage(WorkerPool pool) {
        Zombie first = this.create(EntityTypes.ZOMBIE);
        Zombie second = this.create(EntityTypes.ZOMBIE);
        float left = first.getHealth() - 5;
        CyclicBarrier both = new CyclicBarrier(2);
        this.wave(pool, List.of(this.fight(first, second, both), this.fight(second, first, both)));
        check(Math.abs(left - first.getHealth()) < 0.01F && Math.abs(left - second.getHealth()) < 0.01F,
                "mutual damage was lost: " + first.getHealth() + ", " + second.getHealth());
        this.interactions.takeCounts();
    }

    /** A tick that does 5 damage in 50 blows, once both have begun. */
    private Runnable fight(Zombie attacker, Zombie victim, CyclicBarrier both) {
        return this.tick(attacker, () -> {
            await(both);
            for (int i = 0; i < 50; i++) {
                victim.damageCooldownTime = 0;
                victim.hurtServer(this.level, this.level.damageSources().generic(), 0.1F);
            }
        });
    }

    /** A tick's writes to itself take no lock; its block changes and writes to others are counted foreign writes. */
    private void checkOwnAndSharedWrites(WorkerPool pool) {
        Zombie self = this.create(EntityTypes.ZOMBIE);
        Zombie other = this.create(EntityTypes.ZOMBIE);
        BlockPos pos = new BlockPos(3, this.level.getMaxY() - 4, 3);
        this.level.getChunkAt(pos);

        this.wave(pool, List.of(
                this.tick(self, () -> {
                    self.setDeltaMovement(1, 2, 3);
                    self.setPos(1, 80, 1);
                    self.setHealth(5);
                    check(this.interactions.takeCounts().values().stream().allMatch(count -> count == 0),
                            "own writes were treated as foreign");
                    check(this.level.setBlock(pos, Blocks.STONE.defaultBlockState(), Block.UPDATE_ALL),
                            "block change failed");
                    other.setDeltaMovement(4, 5, 6);
                    other.setPos(2, 80, 2);
                    other.setHealth(6);
                }),
                this.tick(other, () -> {
                })));

        check(this.level.getBlockState(pos).is(Blocks.STONE), "block change was lost");
        this.level.setBlock(pos, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
        check(other.getDeltaMovement().equals(new Vec3(4, 5, 6)) && other.getX() == 2 && other.getHealth() == 6,
                "foreign writes were lost");
        Map<Interactions.Write, Long> counts = this.interactions.takeCounts();
        check(counts.get(Interactions.Write.BLOCK) == 1 && counts.get(Interactions.Write.VELOCITY) == 1
                && counts.get(Interactions.Write.POSITION) >= 1 && counts.get(Interactions.Write.DATA) >= 1,
                "foreign write counts: " + counts);
    }

    /**
     * Concurrent flame-arrow hits against shared targets (hurt + fire + shooter attribution) complete cleanly without
     * unprotected writes.
     */
    private void checkParallelArrowHits(WorkerPool pool) {
        Zombie shooter = this.create(EntityTypes.ZOMBIE);
        List<Zombie> targets = this.zombies(4);
        CyclicBarrier start = new CyclicBarrier(THREADS);
        List<Runnable> ticks = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            Arrow arrow = new Arrow(this.level, shooter, new ItemStack(Items.ARROW), null);
            arrow.setDeltaMovement(2, 0, 0);
            arrow.igniteForSeconds(5);
            arrow.setPos(0, 100 + i, 0);
            Zombie target = targets.get(i % targets.size());
            boolean isFirst = i < THREADS;
            ticks.add(this.tick(arrow, () -> {
                if (isFirst) {
                    await(start);
                }
                target.damageCooldownTime = 0;
                Reflection.call(HIT_ENTITY, arrow, new EntityHitResult(target));
            }));
        }
        this.wave(pool, ticks);
        check(targets.stream().allMatch(target ->
                target.getHealth() < target.getMaxHealth() && target.getRemainingFireTicks() > 0),
                "parallel flame arrows failed to hurt/ignite all targets");
    }

    /** Two players race to pick up the same grounded arrow: exactly one gets it, zero duplication. */
    private void checkParallelArrowPickup(WorkerPool pool) {
        Arrow grounded = new Arrow(EntityTypes.ARROW, this.level);
        grounded.pickup = AbstractArrow.Pickup.ALLOWED;
        grounded.setPos(0, 100, 0);
        Reflection.call(SET_IN_GROUND, grounded, true);
        ServerPlayer first = Fixtures.player(this.level, "ArrowA");
        ServerPlayer second = Fixtures.player(this.level, "ArrowB");
        CyclicBarrier both = new CyclicBarrier(2);
        List<Runnable> ticks = new ArrayList<>();
        for (ServerPlayer player : List.of(first, second)) {
            ticks.add(this.tick(player, () -> {
                await(both);
                grounded.playerTouch(player);
            }));
        }
        this.wave(pool, ticks);

        int pickedUp = first.getInventory().countItem(Items.ARROW) + second.getInventory().countItem(Items.ARROW);
        check(pickedUp == 1 && grounded.isRemoved(), "concurrent arrow pickup duplicated or lost the arrow: count="
                + pickedUp + " removed=" + grounded.isRemoved());
        this.interactions.takeCounts();
    }

    /** One failed tick is skipped; an entity that keeps failing still stops the wave. */
    private void checkAFailedTickIsSkippedOnce(WorkerPool pool) {
        Zombie flaky = this.create(EntityTypes.ZOMBIE);
        Zombie healthy = this.create(EntityTypes.ZOMBIE);
        AtomicBoolean fails = new AtomicBoolean(true);
        AtomicInteger healthyTicks = new AtomicInteger();
        List<Runnable> ticks = List.of(
                this.tick(flaky, () -> {
                    if (fails.get()) {
                        throw new NoSuchElementException("removed by another tick");
                    }
                }),
                this.tick(healthy, healthyTicks::incrementAndGet));
        this.wave(pool, ticks);
        fails.set(false);
        this.wave(pool, ticks); // A clean tick resets the count.
        fails.set(true);
        this.wave(pool, ticks);
        this.wave(pool, ticks);
        Throwable failure = this.failureOf(pool, ticks);
        check(failure != null && Throwables.getCausalChain(failure).stream()
                .anyMatch(NoSuchElementException.class::isInstance),
                "an entity failing three ticks in a row did not stop the wave: " + failure);
        check(healthyTicks.get() == 5, "a failed tick disturbed another entity's ticks: " + healthyTicks);
        check(!this.interactions.isActive(), "a failed wave left the hooks active");
    }

    /** What stops a wave of these ticks, null if it comes to its end. */
    private @Nullable Throwable failureOf(WorkerPool pool, List<Runnable> ticks) {
        try {
            this.wave(pool, ticks);
            return null;
        } catch (Throwable e) {
            return e;
        }
    }

    /** Exact audited vanilla projectiles tick in the flat wave; unsafe/modded subclasses stay serial. */
    private void checkSerialRules() {
        EntityStage stage = LiveServer.vanadium().frame().entities();
        check(stage.requiresSerial(this.create(EntityTypes.TNT))
                && !stage.requiresSerial(this.create(EntityTypes.ZOMBIE)), "serial rules for flat ticking are wrong");
        for (EntityType<?> type : PARALLEL_PROJECTILES) {
            check(!stage.requiresSerial(this.create(type)), type + " should run in the parallel entity wave");
        }
        for (EntityType<?> type : SERIAL_PROJECTILES) {
            check(stage.requiresSerial(this.create(type)), type + " must remain serial");
        }

        // A modded subclass of Arrow must not match the exact-class whitelist.
        Arrow customArrow = new Arrow(EntityTypes.ARROW, this.level) {
        };
        check(stage.requiresSerial(customArrow), "custom Arrow subclass should remain serial");
    }

    private List<Zombie> zombies(int count) {
        List<Zombie> zombies = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            zombies.add(this.create(EntityTypes.ZOMBIE));
        }
        return zombies;
    }

    private <T extends Entity> T create(EntityType<T> type) {
        return Objects.requireNonNull(type.create(this.level, EntitySpawnReason.COMMAND));
    }

    private void wave(WorkerPool pool, List<Runnable> ticks) {
        this.interactions.runWave(() -> pool.runWave(ticks));
    }

    /** A task that runs the body as this entity's tick. */
    private Runnable tick(Entity entity, Runnable body) {
        return () -> this.interactions.tick(entity, _ -> body.run());
    }
}
