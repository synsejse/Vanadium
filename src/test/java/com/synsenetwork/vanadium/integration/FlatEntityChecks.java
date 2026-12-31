package com.synsenetwork.vanadium.integration;

import com.google.common.base.Throwables;
import com.synsenetwork.vanadium.concurrent.InteractionAccess;
import com.synsenetwork.vanadium.concurrent.Interactions;
import com.synsenetwork.vanadium.live.LiveServer;
import com.synsenetwork.vanadium.stage.EntityStage;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.monster.zombie.Zombie;
import net.minecraft.world.entity.projectile.arrow.Arrow;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static com.synsenetwork.vanadium.integration.Races.RACERS;
import static com.synsenetwork.vanadium.live.Checks.check;
import static com.synsenetwork.vanadium.live.Threads.await;

/** Entities ticking in one wave with no isolation: what they do to each other stays whole and never deadlocks. */
final class FlatEntityChecks {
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
    private final Races races;
    private final Interactions interactions = LiveServer.vanadium().interactions();

    FlatEntityChecks(ServerLevel level) {
        this.level = level;
        this.races = new Races(level);
    }

    void run() {
        this.interactions.takeCounts();
        long skipped = this.interactions.skippedTicks();
        this.races.run(() -> {
            this.checkPushesAreNeverLost();
            this.checkLeftoverPushesApplyBeforeTheWaveReturns();
            this.checkForeignDamageWaitsForTheOwner();
            this.checkMutualDamage();
            this.checkOwnAndSharedWrites();
            this.checkAFailedTickIsSkippedOnce();
        });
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
    private void checkPushesAreNeverLost() {
        Zombie bystander = this.races.create(EntityTypes.ZOMBIE);
        List<Zombie> pushers = this.races.racers(EntityTypes.ZOMBIE, 8);
        this.races.together(pushers, pusher -> {
            Zombie next = pushers.get((pushers.indexOf(pusher) + 1) % pushers.size());
            for (int round = 0; round < 100; round++) {
                bystander.push(1, 0, 0);
                bystander.addDeltaMovement(new Vec3(0, 1, 0));
                next.push(0, 0, 1);
            }
            pusher.push(0, 2, 0); // Own push: applied immediately.
            check(pusher.getDeltaMovement().y == 2, "own push was deferred");
        });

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
    private void checkLeftoverPushesApplyBeforeTheWaveReturns() {
        for (int bystanders : List.of(8, 400)) {
            List<Zombie> targets = this.races.racers(EntityTypes.ZOMBIE, bystanders);
            Zombie removed = this.races.create(EntityTypes.ZOMBIE);
            removed.discard();
            long drainsBefore = this.interactions.parallelPushDrains();
            this.races.together(this.races.racers(EntityTypes.ZOMBIE), _ -> {
                for (Zombie target : targets) {
                    target.push(0.5, 0, 0);
                }
                removed.push(1, 0, 0);
            });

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
            check(counts.get(Interactions.Write.PUSH) == RACERS * (bystanders + 1)
                    && counts.get(Interactions.Write.VELOCITY) == 0, "leftover push counts: " + counts);
        }
    }

    private static boolean isInboxEmpty(Entity entity) {
        return ((InteractionAccess) entity).vanadium$impulse().isEmpty();
    }

    /** Damage from another tick lands only after the victim's own tick has finished. */
    private void checkForeignDamageWaitsForTheOwner() {
        Zombie victim = this.races.create(EntityTypes.ZOMBIE);
        Zombie attacker = this.races.create(EntityTypes.ZOMBIE);
        float full = victim.getHealth();
        CountDownLatch victimTicking = new CountDownLatch(1);
        AtomicBoolean endedUnharmed = new AtomicBoolean();
        this.races.wave(List.of(
                this.races.tick(victim, () -> {
                    victimTicking.countDown();
                    Fixtures.awaitWriter(victim);
                    endedUnharmed.set(victim.getHealth() == full);
                }),
                this.races.tick(attacker, () -> {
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
    private void checkMutualDamage() {
        Zombie first = this.races.create(EntityTypes.ZOMBIE);
        Zombie second = this.races.create(EntityTypes.ZOMBIE);
        float left = first.getHealth() - 5;
        this.races.together(List.of(first, second), attacker -> {
            Zombie victim = attacker == first ? second : first;
            for (int i = 0; i < 50; i++) {
                victim.damageCooldownTime = 0;
                victim.hurtServer(this.level, this.level.damageSources().generic(), 0.1F);
            }
        });
        check(Math.abs(left - first.getHealth()) < 0.01F && Math.abs(left - second.getHealth()) < 0.01F,
                "mutual damage was lost: " + first.getHealth() + ", " + second.getHealth());
        this.interactions.takeCounts();
    }

    /** A tick's writes to itself take no lock; its block changes and writes to others are counted foreign writes. */
    private void checkOwnAndSharedWrites() {
        Zombie self = this.races.create(EntityTypes.ZOMBIE);
        Zombie other = this.races.create(EntityTypes.ZOMBIE);
        BlockPos pos = new BlockPos(3, this.level.getMaxY() - 4, 3);
        this.level.getChunkAt(pos);

        this.races.wave(List.of(
                this.races.tick(self, () -> {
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
                this.races.tick(other, () -> {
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

    /** One failed tick is skipped; an entity that keeps failing still stops the wave. */
    private void checkAFailedTickIsSkippedOnce() {
        Zombie flaky = this.races.create(EntityTypes.ZOMBIE);
        Zombie healthy = this.races.create(EntityTypes.ZOMBIE);
        AtomicBoolean fails = new AtomicBoolean(true);
        AtomicInteger healthyTicks = new AtomicInteger();
        List<Runnable> ticks = List.of(
                this.races.tick(flaky, () -> {
                    if (fails.get()) {
                        throw new NoSuchElementException("removed by another tick");
                    }
                }),
                this.races.tick(healthy, healthyTicks::incrementAndGet));
        this.races.wave(ticks);
        fails.set(false);
        this.races.wave(ticks); // A clean tick resets the count.
        fails.set(true);
        this.races.wave(ticks);
        this.races.wave(ticks);
        Throwable failure = this.failureOf(ticks);
        check(failure != null && Throwables.getCausalChain(failure).stream()
                .anyMatch(NoSuchElementException.class::isInstance),
                "an entity failing three ticks in a row did not stop the wave: " + failure);
        check(healthyTicks.get() == 5, "a failed tick disturbed another entity's ticks: " + healthyTicks);
        check(!this.interactions.isActive(), "a failed wave left the hooks active");
    }

    /** What stops a wave of these ticks, null if it comes to its end. */
    private @Nullable Throwable failureOf(List<Runnable> ticks) {
        try {
            this.races.wave(ticks);
            return null;
        } catch (Throwable e) {
            return e;
        }
    }

    /** Exact audited vanilla projectiles tick in the flat wave; unsafe/modded subclasses stay serial. */
    private void checkSerialRules() {
        EntityStage stage = LiveServer.vanadium().frame().entities();
        check(stage.requiresSerial(this.races.create(EntityTypes.TNT))
                && !stage.requiresSerial(this.races.create(EntityTypes.ZOMBIE)),
                "serial rules for flat ticking are wrong");
        for (EntityType<?> type : PARALLEL_PROJECTILES) {
            check(!stage.requiresSerial(this.races.create(type)), type + " should run in the parallel entity wave");
        }
        for (EntityType<?> type : SERIAL_PROJECTILES) {
            check(stage.requiresSerial(this.races.create(type)), type + " must remain serial");
        }

        // A modded subclass of Arrow must not match the exact-class whitelist.
        Arrow customArrow = new Arrow(EntityTypes.ARROW, this.level) {
        };
        check(stage.requiresSerial(customArrow), "custom Arrow subclass should remain serial");
    }
}
