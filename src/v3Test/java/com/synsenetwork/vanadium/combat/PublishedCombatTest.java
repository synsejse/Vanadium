package com.synsenetwork.vanadium.combat;

import com.synsenetwork.vanadium.publication.Publications;
import com.synsenetwork.vanadium.publication.SaveCuts;
import com.synsenetwork.vanadium.publication.SlotKey;
import com.synsenetwork.vanadium.turn.TurnPool;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.synsenetwork.vanadium.live.Threads.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The test's thread is the host. Its live players and mobs are plain fields, set by a strike or the test. */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
final class PublishedCombatTest {
    private static final int DIMENSION = 0;
    private static final int WORKERS = 2;

    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static final Weapon SWORD = new Weapon(Items.IRON_SWORD, 6.0F, 0.0F);
    private static final Weapon BETTER_SWORD = new Weapon(Items.DIAMOND_SWORD, 7.0F, 0.0F);

    private final AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();
    private final Publications publications = new Publications(WORKERS + 1, 8, 16);
    private final TurnPool pool = new TurnPool(WORKERS, 64, 1, (_, thrown) -> this.failure.set(thrown));
    private final PublishedCombat combat = new PublishedCombat(DIMENSION, this.publications,
            this.publications.publisher(WORKERS), this.pool);

    /** Lets go of the turns that a gate holds. */
    private final CountDownLatch release = new CountDownLatch(1);

    @AfterEach
    void noTurnFailed() {
        this.release.countDown();
        this.pool.close();
        assertNull(this.failure.get());
    }

    private static final class LiveAnimal {
        final UUID id;
        Target state = new Target(20.0F, 0.0F, 0, 0.0F, 0.0, 0.0F, 0);
        boolean gone;
        int ticks = 100;
        int hurt;
        int deaths;

        LiveAnimal() {
            this(UUID.randomUUID());
        }

        LiveAnimal(UUID id) {
            this.id = id;
        }

        void setHealth(float health) {
            this.state = new Target(health, this.state.absorption(), this.state.armor(), this.state.toughness(),
                    this.state.knockbackResistance(), this.state.lastHurt(), this.state.cooldownEnd());
        }
    }

    private final class LivePlayer {
        /** Each at home on another worker, so that one that is held doesn't keep the other waiting for a thief. */
        final UUID id;
        Weapon weapon = SWORD;
        boolean sprinting;
        boolean outOfReach;
        final AttackerTurn turn;

        /** The player as a target. */
        final LiveAnimal body;

        /** Strikes that vanilla's attack was called for. */
        int attacks;

        LivePlayer(int home) {
            this.id = new UUID(0, home);
            this.body = new LiveAnimal(this.id);
            this.turn = Objects.requireNonNull(combat.join(this.id, this.weapon));
        }

        boolean hit(LiveAnimal animal) {
            Swing swing = new Swing(1.0F, this.sprinting, false, false, 0.0F, Vec3.ZERO, new Vec3(2, 0, 0),
                    animal.ticks);
            return combat.submit(this.turn, this.weapon, animal.id, animal.state, swing,
                    new PlainStrike(this, animal, this.weapon, swing));
        }
    }

    /** Vanilla's attack on plain fields: with the blow if there is one, and else from what is there. */
    private record PlainStrike(LivePlayer player, LiveAnimal animal, Weapon held, Swing swing) implements StrikeHost {
        @Override
        public boolean isPossible() {
            return !this.player.outOfReach && this.player.body.state.health() > 0.0F
                    && !this.animal.gone && this.animal.state.health() > 0.0F
                    && this.player.weapon.item() == this.held.item();
        }

        @Override
        public Weapon weapon() {
            return this.player.weapon;
        }

        @Override
        public Target target() {
            return this.animal.state;
        }

        @Override
        public int targetTick() {
            return this.animal.ticks;
        }

        @Override
        public void land(@Nullable Blow decided) {
            this.player.attacks++;
            Blow blow = decided != null ? decided : MeleeRules.decide(
                    new Swing(this.swing.charge(), this.player.sprinting, false, false, 0.0F, this.swing.from(),
                            this.swing.at(), this.animal.ticks),
                    new Attacker(this.player.weapon, false), this.animal.state, 0);
            if (blow.hurts()) {
                this.animal.hurt++;
                this.animal.state = this.animal.state.hurt(blow.dealt(), blow.damage(), blow.after().cooldownEnd());
                this.animal.deaths += this.animal.state.health() <= 0.0F ? 1 : 0;
                this.player.sprinting &= !blow.sprintHit();
            }
        }
    }

    /** Until turns have decided so many strikes since the start, which the live ones don't know of yet. */
    private void awaitDecided(int strikes) {
        await(() -> this.combat.progress().decided() == strikes, "a strike was not decided");
    }

    private void assertEnded(int landed, int handedOver, int refused) {
        CombatProgress progress = this.combat.progress();
        assertEquals(landed, progress.landed(), "landed");
        assertEquals(handedOver, progress.handedOver(), "handed over");
        assertEquals(refused, progress.refused(), "refused");
        assertEquals(progress.submitted(), progress.finished());
    }

    private void assertNothingPublished(SlotKey<?> key) {
        assertNull(this.publications.slots().find(key.dimension(), key.kind(), key.high(), key.low()),
                () -> key + " is left");
    }

    @Test
    void aBlowLandsOnceAndOnlyWhenTheHostSettles() {
        LivePlayer player = new LivePlayer(0);
        LiveAnimal cow = new LiveAnimal();
        assertTrue(player.hit(cow));
        this.awaitDecided(1);
        assertEquals(20.0F, cow.state.health());

        this.combat.settle();
        this.combat.settle();
        assertEquals(14.0F, cow.state.health());
        assertEquals(1, cow.hurt);
        this.assertEnded(1, 0, 0);
        this.assertNothingPublished(Target.key(DIMENSION, cow.id));
        this.assertNothingPublished(Strike.key(DIMENSION, 1));
    }

    /** Nobody knows yet whether it happens. */
    @Test
    void anOpenStrikeReachesNoSave() {
        new LivePlayer(0).hit(new LiveAnimal());
        this.awaitDecided(1);

        CountDownLatch drained = new CountDownLatch(1);
        SaveCuts.Cut cut = this.publications.saves().begin(0, _ -> drained.countDown());
        await(drained, "a strike kept the save waiting");
        cut.seal();
        assertTrue(cut.changes().isEmpty());
        cut.finish(Set.of());
    }

    /** Both have planned with the unhurt cow before either publishes, so one has to decide again. */
    @Test
    void simultaneousEqualHitsHurtOnce() {
        for (int round = 1; round <= 50; round++) {
            CyclicBarrier bothPlanned = new CyclicBarrier(2);
            AtomicInteger planned = new AtomicInteger();
            this.combat.setGate((_, _) -> {
                if (planned.incrementAndGet() <= 2) {
                    await(bothPlanned);
                }
            });
            LivePlayer first = new LivePlayer(2 * round);
            LivePlayer second = new LivePlayer(2 * round + 1);
            LiveAnimal cow = new LiveAnimal();
            first.hit(cow);
            second.hit(cow);
            this.awaitDecided(2 * round);
            assertTrue(this.combat.progress().retried() >= round);

            this.combat.settle();
            assertEquals(14.0F, cow.state.health());
            assertEquals(1, cow.hurt);
            this.assertEnded(2 * round, 0, 0);
            this.combat.leave(first.turn);
            this.combat.leave(second.turn);
        }
    }

    /** Whichever comes first, the cow loses what the harder hit does. */
    @Test
    void aHarderHitAddsTheDifference() {
        LivePlayer first = new LivePlayer(0);
        LivePlayer second = new LivePlayer(1);
        second.weapon = BETTER_SWORD;
        LiveAnimal cow = new LiveAnimal();
        first.hit(cow);
        this.awaitDecided(1);
        second.hit(cow);
        this.awaitDecided(2);

        this.combat.settle();
        assertEquals(13.0F, cow.state.health());
        assertEquals(2, cow.hurt);
        this.assertEnded(2, 0, 0);
    }

    @Test
    void onlyOneOfTwoKills() {
        LivePlayer first = new LivePlayer(0);
        LivePlayer second = new LivePlayer(1);
        LiveAnimal cow = new LiveAnimal();
        cow.setHealth(3.0F);
        first.hit(cow);
        second.hit(cow);
        this.awaitDecided(2);

        this.combat.settle();
        assertEquals(1, cow.deaths);
        assertEquals(1, first.attacks + second.attacks);
        this.assertEnded(1, 0, 1);
    }

    /** The held one is vanilla's after a while. Its turn goes on afterwards, and finds nothing left to do. */
    @Test
    void aHeldTurnHoldsUpNobodyAndCannotHitLater() {
        LivePlayer slow = new LivePlayer(0);
        LivePlayer fast = new LivePlayer(1);
        LiveAnimal contested = new LiveAnimal();
        LiveAnimal other = new LiveAnimal();
        CountDownLatch held = new CountDownLatch(1);
        this.combat.setGate((attacker, _) -> {
            if (attacker.equals(slow.id)) {
                held.countDown();
                await(this.release);
            }
        });
        slow.hit(contested);
        await(held, "the turn was not held");

        fast.hit(other);
        fast.hit(contested);
        this.awaitDecided(2);
        this.combat.settle();
        assertEquals(14.0F, other.state.health());
        assertEquals(14.0F, contested.state.health());
        assertEquals(0, slow.attacks);

        while (slow.attacks == 0) {
            this.combat.settle();
        }
        // It was hit just as hard a moment ago.
        assertEquals(14.0F, contested.state.health());
        this.assertEnded(2, 1, 0);

        this.release.countDown();
        await(() -> this.combat.progress().retried() == 1, "the held turn published after its strike had ended");
        contested.ticks += Target.HURT_COOLDOWN;
        assertTrue(slow.hit(contested));
        this.awaitDecided(3);
        this.combat.settle();
        assertEquals(8.0F, contested.state.health());
        assertEquals(2, slow.attacks);
    }

    /** What the second was decided on top of never was, so both count from what is there. */
    @Test
    void aChangedTargetIsWorkedOutAgainOnce() {
        LivePlayer first = new LivePlayer(0);
        LivePlayer second = new LivePlayer(1);
        LiveAnimal cow = new LiveAnimal();
        first.hit(cow);
        second.hit(cow);
        this.awaitDecided(2);
        cow.setHealth(10.0F);

        this.combat.settle();
        this.combat.settle();
        assertEquals(4.0F, cow.state.health());
        assertEquals(1, cow.hurt);
        assertEquals(2, first.attacks + second.attacks);
        this.assertEnded(0, 2, 0);
    }

    @Test
    void newArmorCounts() {
        LivePlayer player = new LivePlayer(0);
        LiveAnimal cow = new LiveAnimal();
        player.hit(cow);
        this.awaitDecided(1);
        cow.state = new Target(20.0F, 0.0F, 20, 8.0F, 0.0, 0.0F, 0);

        this.combat.settle();
        assertTrue(cow.state.health() > 14.0F);
        this.assertEnded(0, 1, 0);
    }

    @Test
    void whatCannotMeetDoesNotHit() {
        LivePlayer player = new LivePlayer(0);
        LiveAnimal cow = new LiveAnimal();
        player.hit(cow);
        this.awaitDecided(1);
        player.outOfReach = true;
        this.combat.settle();

        player.outOfReach = false;
        player.hit(cow);
        this.awaitDecided(2);
        player.weapon = BETTER_SWORD;
        this.combat.settle();

        player.hit(cow);
        this.awaitDecided(3);
        cow.gone = true;
        this.combat.settle();
        assertEquals(0, player.attacks);
        assertEquals(20.0F, cow.state.health());
        this.assertEnded(0, 0, 3);
    }

    /** The first blow never happened, so the one on top of it can't be taken as it is. */
    @Test
    void aStrikeBehindARefusedOneStillHurts() {
        LivePlayer first = new LivePlayer(0);
        LivePlayer second = new LivePlayer(1);
        LiveAnimal cow = new LiveAnimal();
        first.hit(cow);
        this.awaitDecided(1);
        second.hit(cow);
        this.awaitDecided(2);
        first.outOfReach = true;

        this.combat.settle();
        assertEquals(14.0F, cow.state.health());
        assertEquals(1, second.attacks);
        this.assertEnded(0, 1, 1);
    }

    /** As before another item comes into the hand. */
    @Test
    void aStrikeThatCannotWaitLandsWithoutItsTurn() {
        LivePlayer player = new LivePlayer(0);
        LiveAnimal cow = new LiveAnimal();
        CountDownLatch held = new CountDownLatch(1);
        this.combat.setGate((_, _) -> {
            held.countDown();
            await(this.release);
        });
        player.hit(cow);
        await(held, "the turn was not held");
        this.combat.settleAll(player.turn);
        assertEquals(14.0F, cow.state.health());

        this.release.countDown();
        await(() -> this.combat.progress().retried() == 1, "the turn published after its strike had ended");
        this.combat.settle();
        assertEquals(1, cow.hurt);
        this.assertEnded(0, 1, 0);
    }

    /** With another weapon the earlier strikes have to end first, which the caller does. */
    @Test
    void openStrikesShareAWeapon() {
        LivePlayer player = new LivePlayer(0);
        player.hit(new LiveAnimal());
        this.awaitDecided(1);
        player.weapon = BETTER_SWORD;
        LiveAnimal cow = new LiveAnimal();
        assertFalse(player.hit(cow));
        this.combat.settleAll(player.turn);
        assertTrue(player.hit(cow));
        this.awaitDecided(2);
        this.combat.settle();
        assertEquals(13.0F, cow.state.health());
    }

    @Test
    void aSprintIsSpentByTheFirstOfTwoOpenStrikes() {
        LivePlayer player = new LivePlayer(0);
        player.sprinting = true;
        LiveAnimal first = new LiveAnimal();
        LiveAnimal second = new LiveAnimal();
        player.hit(first);
        player.hit(second);
        this.awaitDecided(2);
        Attacker published = this.publications.slots().slot(Attacker.key(DIMENSION, player.id)).observe().value();
        assertEquals(new Attacker(SWORD, true), published);
        this.combat.settle();
        assertFalse(player.sprinting);

        // The next sprint is a new one.
        player.sprinting = true;
        player.hit(new LiveAnimal());
        this.awaitDecided(3);
        this.combat.settle();
        assertFalse(player.sprinting);
        this.assertEnded(3, 0, 0);
    }

    /** Each is the attacker of one strike and the target of the other, which no two plans share. */
    @Test
    void playersWhoHitEachOtherDecideIndependently() {
        CyclicBarrier bothPlanned = new CyclicBarrier(2);
        this.combat.setGate((_, _) -> await(bothPlanned));
        LivePlayer first = new LivePlayer(0);
        LivePlayer second = new LivePlayer(1);
        first.hit(second.body);
        second.hit(first.body);
        this.awaitDecided(2);
        assertEquals(0, this.combat.progress().retried());

        this.combat.settle();
        assertEquals(14.0F, first.body.state.health());
        assertEquals(14.0F, second.body.state.health());
        assertEquals(1, first.body.hurt);
        assertEquals(1, second.body.hurt);
        this.assertEnded(2, 0, 0);
    }

    /** Although the other one has an open strike from before both clicks. */
    @Test
    void theEarlierOfTwoDeadlyClicksWins() {
        LivePlayer first = new LivePlayer(0);
        LivePlayer second = new LivePlayer(1);
        first.body.setHealth(3.0F);
        second.body.setHealth(3.0F);
        LiveAnimal cow = new LiveAnimal();
        second.hit(cow);
        first.hit(second.body);
        second.hit(first.body);
        this.awaitDecided(3);

        this.combat.settle();
        assertEquals(1, cow.hurt);
        assertEquals(1, second.body.deaths);
        assertEquals(0, first.body.hurt);
        assertEquals(3.0F, first.body.state.health());
        this.assertEnded(2, 0, 1);
    }

    /** As before a player disconnects. The attacker's earlier strike comes first, and nobody else's is hurried. */
    @Test
    void nobodyEscapesAnOpenStrikeByLeaving() {
        LivePlayer attacker = new LivePlayer(0);
        LivePlayer bystander = new LivePlayer(1);
        LivePlayer leaving = new LivePlayer(2);
        LiveAnimal before = new LiveAnimal();
        LiveAnimal after = new LiveAnimal();
        LiveAnimal other = new LiveAnimal();
        CountDownLatch held = new CountDownLatch(1);
        this.combat.setGate((id, _) -> {
            if (id.equals(attacker.id)) {
                held.countDown();
                await(this.release);
            }
        });
        attacker.hit(before);
        attacker.hit(leaving.body);
        attacker.hit(after);
        await(held, "the turn was not held");
        bystander.hit(other);
        this.awaitDecided(1);

        this.combat.settleAgainst(leaving.id);
        leaving.body.gone = true;
        assertEquals(1, before.hurt);
        assertEquals(1, leaving.body.hurt);
        assertEquals(14.0F, leaving.body.state.health());
        assertEquals(0, after.hurt);
        assertEquals(0, other.hurt);

        this.release.countDown();
        this.awaitDecided(2);
        this.combat.settle();
        assertEquals(1, after.hurt);
        assertEquals(1, other.hurt);
        assertEquals(1, leaving.body.hurt);
        this.assertEnded(2, 2, 0);
    }

    /** The same player after a respawn is another object, which the strikes on the dead one say nothing about. */
    @Test
    void aStrikeOnAnEarlierLifeDoesNotCountForTheNext() {
        LivePlayer first = new LivePlayer(0);
        LivePlayer second = new LivePlayer(1);
        LiveAnimal dead = new LiveAnimal();
        dead.setHealth(3.0F);
        first.hit(dead);
        this.awaitDecided(1);
        dead.gone = true;
        LiveAnimal respawned = new LiveAnimal(dead.id);
        second.hit(respawned);
        this.awaitDecided(2);

        this.combat.settle();
        assertEquals(0, dead.hurt);
        assertEquals(1, respawned.hurt);
        assertEquals(14.0F, respawned.state.health());
        this.assertEnded(0, 1, 1);
    }

    @Test
    void whoLeavesHitsNobody() {
        LivePlayer leaving = new LivePlayer(0);
        LivePlayer staying = new LivePlayer(1);
        LiveAnimal cow = new LiveAnimal();
        leaving.hit(cow);
        this.awaitDecided(1);
        staying.hit(cow);
        this.combat.leave(leaving.turn);
        this.assertNothingPublished(Attacker.key(DIMENSION, leaving.id));

        this.combat.settle();
        assertEquals(0, leaving.attacks);
        assertEquals(1, cow.hurt);
        assertEquals(1, this.combat.progress().dropped());
        // The same player comes back, as after a respawn.
        assertNotNull(this.combat.join(leaving.id, SWORD));
    }

    @Test
    void closingEndsWhatIsDecidedAndNothingElse() {
        LivePlayer player = new LivePlayer(0);
        LivePlayer held = new LivePlayer(1);
        LiveAnimal cow = new LiveAnimal();
        LiveAnimal other = new LiveAnimal();
        this.combat.setGate((attacker, _) -> {
            if (attacker.equals(held.id)) {
                await(this.release);
            }
        });
        held.hit(other);
        player.hit(cow);
        this.awaitDecided(1);

        this.combat.close();
        this.combat.close();
        assertEquals(14.0F, cow.state.health());
        assertEquals(20.0F, other.state.health());
        assertFalse(player.hit(cow));
        assertEquals(1, this.combat.progress().landed());
        assertEquals(1, this.combat.progress().dropped());
    }
}
