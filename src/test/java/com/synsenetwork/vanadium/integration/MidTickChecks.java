package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.concurrent.InteractionAccess;
import com.synsenetwork.vanadium.concurrent.Interactions;
import com.synsenetwork.vanadium.concurrent.OwnerLocks;
import com.synsenetwork.vanadium.live.LiveServer;
import com.synsenetwork.vanadium.live.Reflection;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.animal.allay.Allay;
import net.minecraft.world.entity.animal.pig.Pig;
import net.minecraft.world.entity.monster.Shulker;
import net.minecraft.world.entity.vehicle.boat.Boat;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.gameevent.GameEvent;
import net.minecraft.world.phys.Vec3;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static com.synsenetwork.vanadium.integration.Fixtures.awaitWriter;
import static com.synsenetwork.vanadium.integration.Races.ORIGIN;
import static com.synsenetwork.vanadium.live.Checks.check;
import static com.synsenetwork.vanadium.live.Threads.await;

/** What others do to an entity in the middle of its tick. Gates hold every step. */
final class MidTickChecks {
    private static final Field PEEK = Reflection.field(Shulker.class, "currentPeekAmount");
    private static final Method LIFT = Reflection.method(Shulker.class, "onPeekAmountChange");

    private final ServerLevel level;
    private final Interactions interactions = LiveServer.vanadium().interactions();
    private final Races races;

    MidTickChecks(ServerLevel level) {
        this.level = level;
        this.races = new Races(level);
    }

    void run() {
        this.races.run(() -> {
            this.races.raceOnce("pickedUp", this::pickedUp);
            this.races.raceOnce("pulledOff", this::pulledOff);
            this.races.raceOnce("shulkerLid", this::shulkerLid);
            this.races.raceOnce("allayMusic", this::allayMusic);
        });
        System.out.println("MID_TICK_CHECKS_PASSED");
    }

    /**
     * A boat picks up a pig that is just hitting somebody, and ticks its passengers. The pig's own tick is not over, so
     * it does not tick as a passenger too, and the rest of its tick waits until the boat's is over.
     */
    private boolean pickedUp() {
        Pig victim = this.races.create(EntityTypes.PIG);
        CountDownLatch hitting = new CountDownLatch(1);
        CountDownLatch aboard = new CountDownLatch(1);
        AtomicInteger rides = new AtomicInteger();
        AtomicBoolean isBoatDone = new AtomicBoolean();
        AtomicBoolean waited = new AtomicBoolean();

        Pig pig = new Pig(EntityTypes.PIG, this.level) {
            @Override
            public void rideTick() {
                rides.incrementAndGet();
            }
        };
        Boat boat = new Boat(EntityTypes.OAK_BOAT, this.level, () -> Items.OAK_BOAT) {
            @Override
            public void tick() {
                await(hitting);
                check(pig.startRiding(this, true, false), "the pig cannot ride");
                aboard.countDown();
            }
        };

        this.add(pig);
        this.add(boat);
        this.races.wave(List.of(
                this.races.tick(pig, () -> {
                    check(this.interactions.enter(victim, Interactions.Write.HURT), "the victim needs no scope");
                    try {
                        hitting.countDown();
                        await(aboard);
                    } finally {
                        this.interactions.exit();
                    }
                    waited.set(isBoatDone.get());
                }),
                this.races.tick(boat, () -> {
                    this.level.tickNonPassenger(boat);
                    awaitWriter(boat);
                    isBoatDone.set(true);
                })));
        return pig.getVehicle() == boat && rides.get() == 0 && waited.get();
    }

    /**
     * Somebody pulls a pig off its boat while it ticks as a passenger and is hitting somebody. It goes on as the owner
     * of itself alone. Its own task, which finds it without a vehicle now, does not tick it at the same time.
     */
    private boolean pulledOff() {
        Pig victim = this.races.create(EntityTypes.PIG);
        CountDownLatch hitting = new CountDownLatch(1);
        CountDownLatch alone = new CountDownLatch(1);
        CountDownLatch refused = new CountDownLatch(1);
        AtomicInteger ownTicks = new AtomicInteger();
        AtomicBoolean ownsItself = new AtomicBoolean();
        AtomicBoolean ownsBoat = new AtomicBoolean();

        Boat boat = new Boat(EntityTypes.OAK_BOAT, this.level, () -> Items.OAK_BOAT) {
            @Override
            public void tick() {
            }
        };
        Pig pig = new Pig(EntityTypes.PIG, this.level) {
            @Override
            public void rideTick() {
                Interactions interactions = MidTickChecks.this.interactions;
                check(interactions.enter(victim, Interactions.Write.HURT), "the victim needs no scope");
                try {
                    hitting.countDown();
                    await(refused);
                } finally {
                    interactions.exit();
                }
                ownsItself.set(isOwned(this) && !isOwned(boat));
            }
        };

        this.add(pig);
        this.add(boat);
        check(pig.startRiding(boat, true, false), "the pig cannot ride");
        this.races.wave(List.of(
                this.races.tick(boat, () -> {
                    this.level.tickNonPassenger(boat);
                    ownsBoat.set(isOwned(boat) && !isOwned(pig));
                }),
                this.races.tick(this.races.create(EntityTypes.PIG), () -> {
                    await(hitting);
                    pig.stopRiding();
                    alone.countDown();
                }),
                () -> {
                    await(alone);
                    this.races.tick(pig, ownTicks::incrementAndGet).run();
                    refused.countDown();
                }));
        return pig.getVehicle() == null && ownTicks.get() == 0 && ownsItself.get() && ownsBoat.get();
    }

    /** A lid lifts a pig that is just taking a step: it ends up further, and higher. */
    private boolean shulkerLid() {
        Shulker shulker = this.races.create(EntityTypes.SHULKER);
        Reflection.set(PEEK, shulker, 0.5F);
        Pig pig = this.races.create(EntityTypes.PIG);
        pig.setPos(pig.position().add(0, 1.25, 0));
        this.add(pig);
        Vec3 from = pig.position();
        CountDownLatch stepping = new CountDownLatch(1);
        this.races.wave(List.of(
                this.races.tick(pig, () -> {
                    stepping.countDown();
                    awaitWriter(pig);
                    pig.setPos(from.add(1, 0, 0));
                }),
                this.races.tick(shulker, () -> {
                    await(stepping);
                    Reflection.call(LIFT, shulker);
                })));
        return pig.position().equals(from.add(1, 0.5, 0));
    }

    /**
     * The music stops near an allay whose own tick causes an event. Both need the listeners of the section. Neither may
     * wait for the other, which {@link Races#run} would count as a timeout.
     */
    private boolean allayMusic() {
        BlockPos jukebox = ORIGIN.below();
        this.races.place(jukebox, Blocks.JUKEBOX);
        Allay allay = this.races.create(EntityTypes.ALLAY);
        this.add(allay);
        allay.setJukeboxPlaying(jukebox, true);
        check(allay.isDancing(), "the allay does not dance");
        CountDownLatch dancing = new CountDownLatch(1);
        AtomicBoolean hasStopped = new AtomicBoolean();
        OwnerLocks.Lock lock = ((InteractionAccess) allay).vanadium$tickLock();
        this.races.wave(List.of(
                this.races.tick(allay, () -> {
                    dancing.countDown();
                    while (!hasStopped.get() && !lock.hasQueuedThreads()) {
                        Thread.onSpinWait();
                    }
                    this.level.gameEvent(allay, GameEvent.STEP, allay.position());
                }),
                this.races.tick(this.races.create(EntityTypes.PIG), () -> {
                    await(dancing);
                    this.level.gameEvent(null, GameEvent.JUKEBOX_STOP_PLAY, jukebox);
                    hasStopped.set(true);
                })));
        return !allay.isDancing();
    }

    private void add(Entity entity) {
        if (entity.position().lengthSqr() == 0) {
            entity.setPos(ORIGIN.getX() + 0.5, ORIGIN.getY(), ORIGIN.getZ() + 0.5);
        }
        check(this.level.addFreshEntity(entity), entity + " was not added");
    }

    private static boolean isOwned(Entity entity) {
        return ((InteractionAccess) entity).vanadium$tickLock().isHeldByCurrentThread();
    }
}
