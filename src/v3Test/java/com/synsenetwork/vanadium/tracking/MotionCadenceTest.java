package com.synsenetwork.vanadium.tracking;

import com.synsenetwork.vanadium.turn.TurnClock;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import net.minecraft.SharedConstants;
import net.minecraft.network.protocol.game.ClientboundEntityPositionSyncPacket;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static com.synsenetwork.vanadium.live.Threads.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * How often the viewers of a mob hear of its motion, and that they miss nothing that they need. An offer is written
 * with the newest pose by then. So a test that expects the offered one runs the event loop before the next slot.
 */
@Timeout(60)
final class MotionCadenceTest {
    private static final int MOB = 7;

    /** Vanilla's for every mob that has turns. */
    private static final int INTERVAL = 3;

    /** As of an entity type without an interval: after the first pose nothing is due by itself. */
    private static final int NO_INTERVAL = Integer.MAX_VALUE;

    /** In blocks per slot, as a cow walks. */
    private static final double WALK = 0.1;

    private static final ServerEntityAccess NO_RESYNC = () -> {
    };

    private final TestObserver observer = new TestObserver(64);

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static void move(MotionPublisher publisher, long slot, double x) {
        publisher.publish(slot, new Vec3(x, 0.0, 0.0), 0.0F, 0.0F, true);
    }

    /** A mob that the observer has. */
    private MotionPublisher begin(EntityMotion motion) {
        this.observer.add(motion, MOB, NO_RESYNC);
        MotionPublisher publisher = motion.begin(MOB);
        this.observer.runLoop();
        return publisher;
    }

    /** Without the packet that added the mob. */
    private List<String> moves() {
        this.observer.runLoop();
        List<String> story = this.observer.story();
        return story.subList(1, story.size());
    }

    private double lastX() {
        return TestObserver.x((ClientboundEntityPositionSyncPacket) this.observer.written.getLast());
    }

    @Test
    void tellsOfAWalkOncePerInterval() {
        MotionPublisher publisher = this.begin(new EntityMotion(INTERVAL));
        List<Integer> told = new ArrayList<>();
        for (int slot = 0; slot < 300; slot++) {
            int before = this.moves().size();
            move(publisher, slot, slot * WALK);
            if (this.moves().size() > before) {
                told.add(slot);
                assertEquals(slot * WALK, this.lastX(), "the viewer got an older pose");
            }
        }

        assertEquals(0, told.getFirst(), "the first pose waited");
        for (int i = 2; i < told.size(); i++) {
            assertEquals(INTERVAL, told.get(i) - told.get(i - 1));
        }
        assertTrue(told.size() >= 300 / INTERVAL, () -> "only " + told.size() + " poses were sent");
    }

    /** An offer that is written late brings the pose of that moment, and the cadence adds none for the older one. */
    @Test
    void aLateEventLoopWritesTheNewestPoseOncePerOffer() {
        MotionPublisher publisher = this.begin(new EntityMotion(INTERVAL));
        int told = 0;
        for (int slot = 0; slot < 300; slot++) {
            move(publisher, slot, slot * WALK);
            if (slot % 2 == 0) {
                continue;
            }

            int now = this.moves().size();
            assertTrue(now <= told + 1, "one offer was written twice");
            if (now > told) {
                assertEquals(slot * WALK, this.lastX(), "the viewer got an older pose");
            }
            told = now;
        }

        // The first interval can have begun before slot 0.
        int sent = told;
        assertTrue(sent >= 300 / INTERVAL && sent <= 300 / INTERVAL + 1, () -> sent + " poses were sent");
    }

    /** Wherever in the interval it stops. */
    @Test
    void tellsWhereABodyHasStoppedAndNothingAfterThat() {
        for (int walked = 1; walked <= 2 * INTERVAL; walked++) {
            TestObserver viewer = new TestObserver(64);
            EntityMotion motion = new EntityMotion(INTERVAL);
            viewer.add(motion, MOB, NO_RESYNC);
            MotionPublisher publisher = motion.begin(MOB);
            for (int slot = 0; slot < walked + INTERVAL; slot++) {
                move(publisher, slot, Math.min(slot, walked) * WALK);
                viewer.runLoop();
            }
            assertEquals(walked * WALK,
                    TestObserver.x((ClientboundEntityPositionSyncPacket) viewer.written.getLast()));

            int told = viewer.written.size();
            for (int slot = walked + INTERVAL; slot < 100; slot++) {
                move(publisher, slot, walked * WALK);
                viewer.runLoop();
            }
            assertEquals(told, viewer.written.size(), "a standing body was sent again");
        }
    }

    @Test
    void tellsOfALandingWithinTheInterval() {
        MotionPublisher publisher = this.begin(new EntityMotion(INTERVAL));
        publisher.publish(0, Vec3.ZERO, 0.0F, 0.0F, false);
        for (int slot = 1; slot <= INTERVAL; slot++) {
            publisher.publish(slot, Vec3.ZERO, 0.0F, 0.0F, true);
        }
        this.observer.runLoop();
        assertTrue(((ClientboundEntityPositionSyncPacket) this.observer.written.getLast()).onGround());
    }

    /** An owner that runs in every fourth slot is due each time, whichever slot its cadence has. */
    @Test
    void aTurnThatMissedItsSlotIsDueInTheNext() {
        MotionPublisher publisher = this.begin(new EntityMotion(INTERVAL));
        for (int turn = 0; turn < 20; turn++) {
            move(publisher, turn * (INTERVAL + 1L), turn * WALK);
            assertEquals(turn + 1, this.moves().size());
        }
    }

    @Test
    void aLongMoveOrAPushDoesNotWait() {
        MotionPublisher publisher = this.begin(new EntityMotion(NO_INTERVAL));
        move(publisher, 0, 0.0);
        assertEquals(List.of("move 7 to 0.0"), this.moves());
        move(publisher, 1, 0.25);
        assertEquals(List.of("move 7 to 0.0"), this.moves(), "a short move did not wait");
        move(publisher, 2, 0.5);
        assertEquals(List.of("move 7 to 0.0", "move 7 to 0.5"), this.moves(), "what adds up counts");
        move(publisher, 3, 64.0);
        assertEquals("move 7 to 64.0", this.moves().getLast());

        publisher.expedite();
        move(publisher, 4, 64.25);
        assertEquals("move 7 to 64.25", this.moves().getLast());
        move(publisher, 5, 64.5);
        assertEquals("move 7 to 64.25", this.moves().getLast(), "one push counted twice");
    }

    @Test
    void flushTellsWhatWasHeldBackOnce() {
        MotionPublisher publisher = this.begin(new EntityMotion(NO_INTERVAL));
        publisher.flush();
        move(publisher, 0, 0.0);
        assertEquals(List.of("move 7 to 0.0"), this.moves());
        move(publisher, 1, 0.25);
        assertEquals(List.of("move 7 to 0.0"), this.moves(), "nothing was held back");
        publisher.flush();
        assertEquals(List.of("move 7 to 0.0", "move 7 to 0.25"), this.moves());

        publisher.flush();
        assertTrue(this.observer.loop.isEmpty(), "the same pose was offered again");
    }

    /** The publisher does not know that the viewer has it already. */
    @Test
    void flushDoesNotRepeatWhatALateOfferBrought() {
        MotionPublisher publisher = this.begin(new EntityMotion(NO_INTERVAL));
        move(publisher, 0, 0.0);
        move(publisher, 1, 0.25);
        assertEquals(List.of("move 7 to 0.25"), this.moves());
        publisher.flush();
        assertEquals(List.of("move 7 to 0.25"), this.moves());
    }

    /** It was added where the live mob is, which may be further than the pose that the others were offered last. */
    @Test
    void aNewViewerGetsThePoseThatOthersStillWaitFor() {
        EntityMotion motion = new EntityMotion(NO_INTERVAL);
        MotionPublisher publisher = this.begin(motion);
        move(publisher, 0, 0.0);
        assertEquals(List.of("move 7 to 0.0"), this.moves());
        move(publisher, 1, 0.25);
        publisher.noteLivePose(1);

        TestObserver late = new TestObserver(64);
        late.add(motion, MOB, NO_RESYNC);
        late.runLoop();
        assertEquals(List.of("add 7", "move 7 to 0.25"), late.story());
        assertEquals(List.of("move 7 to 0.0"), this.moves());
    }

    /** The server thread can see a body that its turn has published before the turn tells the viewers. */
    @Test
    void aNewViewerHearsOfNoPoseFromBeforeItsSpawn() {
        EntityMotion motion = new EntityMotion(NO_INTERVAL);
        MotionPublisher publisher = this.begin(motion);
        move(publisher, 0, 0.0);
        move(publisher, 1, 0.125);
        publisher.noteLivePose(3);
        publisher.noteLivePose(1);

        TestObserver late = new TestObserver(64);
        late.add(motion, MOB, NO_RESYNC);
        late.runLoop();
        move(publisher, 2, 8.0);
        late.runLoop();
        assertEquals(List.of("add 7"), late.story(), "a pose from before the spawn was sent");

        move(publisher, 3, 8.125);
        late.runLoop();
        assertEquals(List.of("add 7", "move 7 to 8.125"), late.story(), "the viewer's first pose waited");
    }

    /** Also if the mob has not moved, so that there is nothing new for the others. */
    @Test
    void aWaitingViewerIsToldOfAStandingMob() {
        EntityMotion motion = new EntityMotion(NO_INTERVAL);
        MotionPublisher publisher = this.begin(motion);
        move(publisher, 0, 1.0);
        publisher.noteLivePose(1);
        TestObserver late = new TestObserver(64);
        late.add(motion, MOB, NO_RESYNC);
        late.runLoop();

        move(publisher, 1, 1.0);
        late.runLoop();
        assertEquals(List.of("add 7", "move 7 to 1.0"), late.story());
        assertEquals(List.of("move 7 to 1.0"), this.moves(), "the other viewer got the same pose twice");
    }

    @Test
    void aSlowViewerHoldsUpNobodyAndGetsTheNewestPose() {
        EntityMotion motion = new EntityMotion(NO_INTERVAL);
        MotionPublisher publisher = this.begin(motion);
        TestObserver slow = new TestObserver(1);
        slow.add(motion, MOB, NO_RESYNC);
        slow.runLoop();

        slow.room = 0;
        move(publisher, 0, 0.0);
        slow.runLoop();
        assertEquals(List.of("move 7 to 0.0"), this.moves());
        move(publisher, 1, 1.0);
        slow.runLoop();
        assertEquals(List.of("move 7 to 0.0", "move 7 to 1.0"), this.moves());
        move(publisher, 2, 1.25);
        assertEquals("move 7 to 1.0", this.moves().getLast(), "the slow viewer's offer reached the other one");
        assertEquals(List.of("add 7"), slow.story());
        slow.read();
        assertEquals(List.of("add 7", "move 7 to 1.25"), slow.story());

        // What the cadence held back for one is not news to the other.
        publisher.flush();
        slow.runLoop();
        assertEquals("move 7 to 1.25", this.moves().getLast());
        assertEquals(List.of("add 7", "move 7 to 1.25"), slow.story());
    }

    /** Vanilla sends the live position then, and its relative moves count from that. */
    @Test
    void nothingHeldBackFollowsTheHandback() {
        EntityMotion motion = new EntityMotion(NO_INTERVAL);
        MotionPublisher publisher = this.begin(motion);
        move(publisher, 0, 0.0);
        move(publisher, 1, 0.25);
        motion.end();
        publisher.flush();
        publisher.expedite();
        move(publisher, 2, 8.0);
        assertEquals(List.of(), this.moves());

        MotionPublisher next = motion.begin(MOB);
        move(next, 3, 0.5);
        assertEquals(List.of("move 7 to 0.5"), this.moves(), "the first pose of another adoption waited");
    }

    /** Mobs of one herd have consecutive ids and get their turns in the same slot. */
    @Test
    void aHerdIsSpreadOverTheInterval() {
        int mobs = 1024;
        int[] due = new int[INTERVAL];
        for (int id = 0; id < mobs; id++) {
            MotionCadence cadence = new MotionCadence(id, INTERVAL);
            assertTrue(cadence.isDue(0));
            int times = 0;
            for (int slot = 1; slot <= INTERVAL; slot++) {
                if (cadence.isDue(slot)) {
                    due[slot - 1]++;
                    times++;
                }
            }
            assertEquals(1, times);
        }
        for (int count : due) {
            assertTrue(count > mobs / INTERVAL * 3 / 4 && count < mobs / INTERVAL * 5 / 4, () -> count + " at once");
        }
    }

    @Test
    void refusesAnIntervalWithoutSlots() {
        assertThrows(IllegalArgumentException.class, () -> new MotionCadence(MOB, 0));
    }

    /**
     * Real turns on a real pool, while the thread that stands for the server's does nothing but read what the client
     * was sent. The body walks and then stands.
     */
    @Test
    void goesOnWithoutTheServerThread() {
        int walkedSlots = 60;
        double end = walkedSlots * WALK;
        MotionPublisher publisher = this.begin(new EntityMotion(INTERVAL));
        TurnClock clock = new TurnClock(0, TimeUnit.MILLISECONDS.toNanos(5));
        AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();
        try (TurnPool pool = new TurnPool(1, 64, 1, (_, thrown) -> failure.set(thrown))) {
            TurnHandle handle = Objects.requireNonNull(pool.admit(TurnPriority.ORDINARY, 0, (owner, _) -> {
                long slot = clock.slot();
                move(publisher, slot, Math.min(slot, walkedSlots) * WALK);
                owner.scheduleSlot(clock, slot + 1);
            }));
            handle.signal();
            await(() -> !this.moves().isEmpty() && this.lastX() == end, "the viewer did not see the body stop");
            handle.retire();
        }

        assertNull(failure.get());
        // One each for the first pose and for the interval that the last one is in, however many slots were missed.
        int most = walkedSlots / INTERVAL + 2;
        int told = this.moves().size();
        assertTrue(told <= most, () -> told + " poses were sent in " + walkedSlots + " slots");
    }
}
