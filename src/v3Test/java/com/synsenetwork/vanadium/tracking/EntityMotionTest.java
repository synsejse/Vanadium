package com.synsenetwork.vanadium.tracking;

import net.minecraft.SharedConstants;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundEntityPositionSyncPacket;
import net.minecraft.network.protocol.game.ClientboundMoveEntityPacket;
import net.minecraft.network.protocol.game.ClientboundRespawnPacket;
import net.minecraft.network.protocol.game.ClientboundStartConfigurationPacket;
import net.minecraft.network.protocol.game.VecDelta;
import net.minecraft.network.protocol.game.VecDeltaCodec;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.PositionPath;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Motion in the stream of its viewers, among what vanilla sends them. */
final class EntityMotionTest {
    private static final int MOB = 7;
    private static final int OTHER_MOB = 8;
    private static final long TIMEOUT_SECONDS = 30;

    /** For mobs whose vanilla tracker has nothing to do. */
    private static final ServerEntityAccess NO_RESYNC = () -> {
    };

    private final EntityMotion motion = new EntityMotion();
    private final TestObserver observer = new TestObserver(64);

    /** A respawn packet initializes the dimension registries even when the test never encodes it. */
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static void move(MotionPublisher publisher, double x) {
        publisher.publish(new Vec3(x, 0.0, 0.0), 0.0F, 0.0F, true);
    }

    @Test
    void tellsWhoeverSawTheMobBeforeItHadTurns() {
        this.observer.add(this.motion, MOB, NO_RESYNC);
        MotionPublisher publisher = this.motion.begin(MOB);
        this.observer.runLoop();
        assertEquals(List.of("add 7"), this.observer.story(), "nothing is published yet");

        publisher.publish(new Vec3(1.0, 2.0, 3.0), 40.0F, 50.0F, false);
        this.observer.runLoop();
        assertEquals(new ClientboundEntityPositionSyncPacket(MOB, PositionPath.of(new Vec3(1.0, 2.0, 3.0)), 40.0F,
                50.0F, false), this.observer.written.getLast());
    }

    @Test
    void sendsNoMotionBeforeTheClientHasTheMob() {
        EntityMotion other = new EntityMotion();
        this.observer.add(other, OTHER_MOB, NO_RESYNC);
        MotionPublisher otherPublisher = other.begin(OTHER_MOB);
        this.observer.runLoop();

        // A turn of the output is in the loop before the add is, and could take the mob's motion with it.
        move(otherPublisher, 1.0);
        MotionPublisher publisher = this.motion.begin(MOB);
        this.observer.add(this.motion, MOB, NO_RESYNC);
        move(publisher, 2.0);
        this.observer.runLoop();
        assertEquals(List.of("add 8", "move 8 to 1.0", "add 7", "move 7 to 2.0"), this.observer.story());
    }

    @Test
    void tellsALateViewerWhereAStandingMobIs() {
        MotionPublisher publisher = this.motion.begin(MOB);
        move(publisher, 3.0);
        this.observer.add(this.motion, MOB, NO_RESYNC);
        this.observer.runLoop();
        assertEquals(List.of("add 7", "move 7 to 3.0"), this.observer.story());
    }

    @Test
    void writesOnlyTheNewestMotionAndTakesOneTaskForIt() {
        this.observer.add(this.motion, MOB, NO_RESYNC);
        MotionPublisher publisher = this.motion.begin(MOB);
        this.observer.runLoop();

        for (int x = 1; x <= 1000; x++) {
            move(publisher, x);
        }
        assertEquals(1, this.observer.loop.size());
        this.observer.runLoop();
        assertEquals(List.of("add 7", "move 7 to 1000.0"), this.observer.story());
    }

    @Test
    void dropsQueuedMotionOfAnEarlierPairingWithTheSameId() {
        this.observer.add(this.motion, MOB, NO_RESYNC);
        MotionPublisher publisher = this.motion.begin(MOB);
        this.observer.runLoop();
        this.observer.room = 0;
        move(publisher, 1.0);
        this.observer.runLoop();

        // Another body with the same id, while the motion of the first still waits for the client.
        this.observer.remove(this.motion, MOB);
        EntityMotion successor = new EntityMotion();
        MotionPublisher successorPublisher = successor.begin(MOB);
        this.observer.add(successor, MOB, NO_RESYNC);
        this.observer.runLoop();
        move(publisher, 2.0);
        move(successorPublisher, 50.0);
        this.observer.read();
        assertEquals(List.of("add 7", "remove 7", "add 7", "move 7 to 50.0"), this.observer.story());
    }

    @Test
    void sendsNothingAfterTheRemovalOrBeforeTheNextAdd() {
        this.observer.add(this.motion, MOB, NO_RESYNC);
        MotionPublisher publisher = this.motion.begin(MOB);
        this.observer.runLoop();

        // The turn of the output comes before the removal in the loop, but runs after the pairing has ended.
        move(publisher, 1.0);
        this.observer.remove(this.motion, MOB);
        move(publisher, 2.0);
        this.observer.add(this.motion, MOB, NO_RESYNC);
        this.observer.runLoop();
        assertEquals(List.of("add 7", "remove 7", "add 7", "move 7 to 2.0"), this.observer.story());
    }

    @Test
    void keepsTheOtherViewersWhenOneLeaves() {
        TestObserver second = new TestObserver(64);
        TestObserver third = new TestObserver(64);
        for (TestObserver viewer : List.of(this.observer, second, third)) {
            viewer.add(this.motion, MOB, NO_RESYNC);
        }
        MotionPublisher publisher = this.motion.begin(MOB);
        second.remove(this.motion, MOB);
        this.observer.remove(this.motion, MOB);
        move(publisher, 1.0);
        for (TestObserver viewer : List.of(this.observer, second, third)) {
            viewer.runLoop();
        }
        assertEquals(List.of("add 7", "remove 7"), this.observer.story());
        assertEquals(List.of("add 7", "remove 7"), second.story());
        assertEquals(List.of("add 7", "move 7 to 1.0"), third.story());
    }

    @Test
    void sendsNoMotionIntoAnotherDimension() {
        this.observer.add(this.motion, MOB, NO_RESYNC);
        MotionPublisher publisher = this.motion.begin(MOB);
        this.observer.runLoop();

        // Vanilla sends the respawn first and takes the player out of the old level after that.
        this.observer.send(new ClientboundRespawnPacket(null, (byte) 0));
        move(publisher, 1.0);
        this.observer.runLoop();
        this.observer.remove(this.motion, MOB);
        this.observer.add(this.motion, MOB, NO_RESYNC);
        this.observer.runLoop();
        assertEquals(List.of("add 7", "ClientboundRespawnPacket", "remove 7", "add 7", "move 7 to 1.0"),
                this.observer.story());
    }

    @Test
    void writesNothingOfAnEarlierPlayPhase() {
        this.observer.add(this.motion, MOB, NO_RESYNC);
        MotionPublisher publisher = this.motion.begin(MOB);
        this.observer.runLoop();
        this.observer.restartPlay();
        move(publisher, 1.0);
        this.observer.runLoop();
        assertEquals(List.of("add 7"), this.observer.story());

        this.observer.remove(this.motion, MOB);
        this.observer.add(this.motion, MOB, NO_RESYNC);
        this.observer.runLoop();
        assertEquals(List.of("add 7", "remove 7", "add 7", "move 7 to 1.0"), this.observer.story());
    }

    /** The server thread closes the session only after the packet that ends the protocol is written. */
    @Test
    void writesNothingBehindTheEndOfThePlayPhase() {
        this.observer.add(this.motion, MOB, NO_RESYNC);
        MotionPublisher publisher = this.motion.begin(MOB);
        this.observer.runLoop();
        this.observer.room = 0;
        move(publisher, 1.0);
        this.observer.runLoop();

        this.observer.send(ClientboundStartConfigurationPacket.INSTANCE);
        this.observer.read();
        assertEquals(List.of("add 7", "ClientboundStartConfigurationPacket"), this.observer.story());
    }

    /** A client that missed motion and one that had it all end up where vanilla's next relative move counts from. */
    @Test
    void givesAllViewersOneBaseWhenVanillaTakesOver() {
        TestObserver slow = new TestObserver(64);
        List<TestObserver> viewers = List.of(this.observer, slow);
        VecDeltaCodec vanilla = new VecDeltaCodec();
        ServerEntityAccess tracker = () -> {
            vanilla.setBase(new Vec3(4.0, 0.0, 0.0));
            viewers.forEach(viewer -> viewer.send(new ClientboundEntityPositionSyncPacket(MOB,
                    PositionPath.of(vanilla.getBase()), 0.0F, 0.0F, true)));
        };
        viewers.forEach(viewer -> viewer.add(this.motion, MOB, tracker));
        MotionPublisher publisher = this.motion.begin(MOB);
        viewers.forEach(TestObserver::runLoop);

        slow.room = 0;
        move(publisher, 3.0);
        viewers.forEach(TestObserver::runLoop);
        move(publisher, 5.0);
        this.motion.end();
        move(publisher, 6.0);
        assertFalse(this.motion.isPublished());

        Vec3 next = new Vec3(4.5, 0.0, 0.0);
        VecDelta delta = Objects.requireNonNull(vanilla.tryEncode(next));
        viewers.forEach(viewer -> viewer.send(new ClientboundMoveEntityPacket.Pos(MOB, delta, true)));
        viewers.forEach(TestObserver::read);

        assertEquals(List.of("add 7", "move 7 to 3.0", "move 7 to 4.0", "Pos"), this.observer.story());
        assertEquals(List.of("add 7", "move 7 to 4.0", "Pos"), slow.story());
        viewers.forEach(viewer -> assertEquals(next, clientPosition(viewer)));
    }

    /** Where vanilla's client has the mob after everything it was sent. */
    private static Vec3 clientPosition(TestObserver viewer) {
        VecDeltaCodec client = new VecDeltaCodec();
        for (Packet<?> packet : viewer.written) {
            if (packet instanceof ClientboundEntityPositionSyncPacket sync) {
                client.setBase(sync.position().endPosition());
            } else if (packet instanceof ClientboundMoveEntityPacket relative) {
                client.setBase(relative.getPositionDelta().decode(client).endPosition());
            }
        }
        return client.getBase();
    }

    @Test
    void ignoresThePublisherOfAnEarlierAdoption() {
        this.observer.add(this.motion, MOB, NO_RESYNC);
        MotionPublisher first = this.motion.begin(MOB);
        assertThrows(IllegalStateException.class, () -> this.motion.begin(MOB));
        this.motion.end();
        assertThrows(IllegalStateException.class, this.motion::end);

        MotionPublisher second = this.motion.begin(MOB);
        move(first, 1.0);
        move(second, 2.0);
        this.observer.runLoop();
        assertEquals(List.of("add 7", "move 7 to 2.0"), this.observer.story());
    }

    @Test
    void skipsWhatLooksTheSameButNotManySmallMoves() {
        this.observer.add(this.motion, MOB, NO_RESYNC);
        MotionPublisher publisher = this.motion.begin(MOB);
        this.observer.runLoop();
        for (double x : new double[] {1.0, 1.0, 1.002, 1.004}) {
            move(publisher, x);
            this.observer.runLoop();
        }
        assertEquals(List.of("add 7", "move 7 to 1.0", "move 7 to 1.004"), this.observer.story());
    }

    @Test
    void comesBackToMotionThatTheFullOutputRefused() {
        TestObserver narrow = new TestObserver(1);
        List<MotionPublisher> publishers = new ArrayList<>();
        for (int entity = 1; entity <= 3; entity++) {
            EntityMotion mob = new EntityMotion();
            narrow.add(mob, entity, NO_RESYNC);
            publishers.add(mob.begin(entity));
        }
        narrow.runLoop();

        narrow.room = 0;
        publishers.forEach(publisher -> move(publisher, 1.0));
        narrow.runLoop();
        publishers.forEach(publisher -> move(publisher, 2.0));
        narrow.read();
        assertEquals(List.of("add 1", "add 2", "add 3", "move 1 to 2.0", "move 2 to 2.0", "move 3 to 2.0"),
                narrow.story());
    }

    @Test
    void doesNotLetOneViewerDelayAnother() {
        TestObserver stalled = new TestObserver(1);
        stalled.add(this.motion, MOB, NO_RESYNC);
        this.observer.add(this.motion, MOB, NO_RESYNC);
        MotionPublisher publisher = this.motion.begin(MOB);
        stalled.runLoop();
        this.observer.runLoop();

        stalled.room = 0;
        for (int x = 1; x <= 3; x++) {
            move(publisher, x);
            stalled.runLoop();
            this.observer.runLoop();
        }
        assertEquals(List.of("add 7"), stalled.story());
        assertEquals(List.of("add 7", "move 7 to 1.0", "move 7 to 2.0", "move 7 to 3.0"), this.observer.story());
    }

    /** What one of them has encoded serves all others, and the one that was slow gets what is new by then. */
    @Test
    void viewersShareOnePacketPerMove() {
        TestObserver slow = new TestObserver(64);
        List<TestObserver> viewers = List.of(this.observer, new TestObserver(64), slow);
        viewers.forEach(viewer -> viewer.add(this.motion, MOB, NO_RESYNC));
        MotionPublisher publisher = this.motion.begin(MOB);
        viewers.forEach(TestObserver::runLoop);

        slow.room = 0;
        move(publisher, 1.0);
        viewers.forEach(TestObserver::runLoop);
        move(publisher, 2.0);
        viewers.forEach(TestObserver::runLoop);
        slow.read();

        assertEquals(2, this.observer.shared.size());
        for (int i = 0; i < 2; i++) {
            assertSame(this.observer.shared.get(i), viewers.get(1).shared.get(i));
        }
        assertEquals(1, slow.shared.size());
        assertSame(this.observer.shared.getLast(), slow.shared.getFirst());
    }

    /** A worker, the server thread and an event loop at once: motion is only ever between an add and its removal. */
    @Test
    void keepsTheOrderWhileThreadsRace() throws Exception {
        int moves = 50_000;
        int pairings = 5_000;
        MotionPublisher publisher = this.motion.begin(MOB);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger running = new AtomicInteger(2);

        try (ExecutorService threads = Executors.newFixedThreadPool(3)) {
            Future<?> worker = threads.submit(() -> {
                start.await();
                for (int x = 1; x <= moves; x++) {
                    move(publisher, x);
                }
                return running.decrementAndGet();
            });
            Future<?> server = threads.submit(() -> {
                start.await();
                for (int i = 0; i < pairings; i++) {
                    this.observer.add(this.motion, MOB, NO_RESYNC);
                    this.observer.remove(this.motion, MOB);
                }
                this.observer.add(this.motion, MOB, NO_RESYNC);
                return running.decrementAndGet();
            });
            Future<?> eventLoop = threads.submit(() -> {
                start.await();
                while (running.get() > 0 && !Thread.currentThread().isInterrupted()) {
                    this.observer.runLoop();
                }
                this.observer.runLoop();
                return null;
            });

            start.countDown();
            try {
                worker.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                server.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                eventLoop.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            } finally {
                threads.shutdownNow();
            }
        }

        boolean present = false;
        double last = 0.0;
        for (Packet<?> packet : this.observer.written) {
            if (packet instanceof ClientboundEntityPositionSyncPacket moved) {
                assertTrue(present, "motion of an entity that the client doesn't have");
                assertTrue(TestObserver.x(moved) >= last, "motion went back");
                last = TestObserver.x(moved);
            } else {
                present = packet instanceof TestObserver.Added;
            }
        }
        assertTrue(present);
        assertEquals(moves, last, "the last motion reached the client");
    }
}
