package com.synsenetwork.vanadium.session;

import com.synsenetwork.vanadium.session.PredictionReceipts.Completion;
import com.synsenetwork.vanadium.session.PredictionReceipts.Reception;
import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundBlockChangedAckPacket;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class PredictionReceiptsTest {
    private static final OutputLimits LIMITS = new OutputLimits(4, 1 << 20, 4, 1 << 20, Long.MAX_VALUE);
    private static final SessionRoute FIRST = new SessionRoute(1, 1, 1);
    private static final SessionRoute SECOND = new SessionRoute(1, 1, 2);
    private static final int CAPACITY = 3;

    private final TestTransport transport = new TestTransport();
    private final PacketOutput output = PacketOutput.open(this.transport, LIMITS);
    private final AtomicInteger heardOfRoom = new AtomicInteger();
    private final PredictionReceipts receipts =
            new PredictionReceipts(this.output, FIRST, CAPACITY, this.heardOfRoom::incrementAndGet);

    private PredictedAction receive(SessionRoute route, int sequence) {
        PredictedAction action = new PredictedAction(route, sequence, List.of(new BlockPos(sequence, 64, -1)));
        assertEquals(Reception.RECEIVED, this.receipts.receive(action));
        return action;
    }

    private static Packet<?> change(int id) {
        return new TestPacket(id);
    }

    private static Packet<?> ack(int sequence) {
        return new ClientboundBlockChangedAckPacket(sequence);
    }

    private void assertWritten(Packet<?>... expected) {
        this.transport.runTurns();
        assertEquals(List.of(expected), this.transport.written);
    }

    @Test
    void acknowledgesOnlyTheCompletedPrefixInTheOrderReceived() {
        PredictedAction first = this.receive(FIRST, 3);
        PredictedAction second = this.receive(FIRST, 7);
        PredictedAction third = this.receive(FIRST, 20);

        assertEquals(Completion.ACCEPTED, this.receipts.complete(third, TestPacket.group(20)));
        assertEquals(Completion.ACCEPTED, this.receipts.complete(second, TestPacket.group(7)));
        this.assertWritten();

        assertEquals(Completion.ACCEPTED, this.receipts.complete(first, TestPacket.group(3)));
        this.assertWritten(change(3), ack(3), change(7), ack(7), change(20), ack(20));
    }

    @Test
    void keepsTheFirstOfTwoResults() {
        PredictedAction blocker = this.receive(FIRST, 1);
        PredictedAction action = this.receive(FIRST, 2);
        this.receipts.complete(action, TestPacket.group(2));
        assertEquals(Completion.DUPLICATE, this.receipts.complete(action, TestPacket.group(99)));

        this.receipts.complete(blocker, PacketGroup.EMPTY);
        assertEquals(Completion.DUPLICATE, this.receipts.complete(action, TestPacket.group(99)));
        this.assertWritten(ack(1), change(2), ack(2));
    }

    @Test
    void anUnpredictedActionNeedsNoAcknowledgementOfItsOwn() {
        this.receipts.complete(this.receive(FIRST, 5), PacketGroup.EMPTY);
        this.receipts.complete(this.receive(FIRST, 0), TestPacket.group(50));
        this.receipts.complete(this.receive(FIRST, 0), PacketGroup.EMPTY);
        this.assertWritten(ack(5), change(50));
    }

    /** Zero is no prediction of the client, also when nothing was acknowledged before. */
    @Test
    void unpredictedActionsAloneAreNeverAcknowledged() {
        this.receipts.complete(this.receive(FIRST, 0), TestPacket.group(50));
        this.receive(FIRST, 0);
        assertTrue(this.receipts.changeRoute(SECOND, TestPacket.group(51)));
        assertTrue(this.receipts.resetRoute(new SessionRoute(1, 2, 3), TestPacket.group(52)));
        this.receipts.complete(this.receive(new SessionRoute(1, 2, 3), 0), TestPacket.group(53));
        this.assertWritten(change(50), change(51), change(52), change(53));
    }

    @Test
    void waitsForTheWholeGroupToFitAndResumesByItself() {
        this.transport.room = 0;
        this.output.tryAppend(TestPacket.group(100, 101, 102));
        this.receipts.complete(this.receive(FIRST, 1), TestPacket.group(1));
        this.assertWritten();

        // Nobody calls the receipts: the output tells them of the space.
        this.transport.read(100);
        this.assertWritten(change(100), change(101), change(102), change(1), ack(1));
    }

    @Test
    void oneSessionNeverWaitsForAnother() {
        TestTransport otherTransport = new TestTransport();
        PacketOutput otherOutput = PacketOutput.open(otherTransport, LIMITS);
        SessionRoute route = new SessionRoute(2, 2, 2);
        PredictionReceipts other = new PredictionReceipts(otherOutput, route, CAPACITY, () -> { });
        this.receive(FIRST, 1);
        this.receipts.complete(this.receive(FIRST, 2), PacketGroup.EMPTY);

        PredictedAction action = new PredictedAction(route, 2, List.of());
        other.receive(action);
        other.complete(action, PacketGroup.EMPTY);
        otherTransport.runTurns();
        assertEquals(List.of(ack(2)), otherTransport.written);
        this.assertWritten();
    }

    @Test
    void turnsActionsAwayWhenFullAndTellsOfRoom() {
        PredictedAction first = this.receive(FIRST, 1);
        this.receive(FIRST, 2);
        this.receive(FIRST, 3);
        PredictedAction held = new PredictedAction(FIRST, 4, List.of());
        assertEquals(Reception.FULL, this.receipts.receive(held));
        assertEquals(0, this.heardOfRoom.get());

        this.receipts.complete(first, PacketGroup.EMPTY);
        assertEquals(1, this.heardOfRoom.get());
        assertEquals(Reception.RECEIVED, this.receipts.receive(held));
    }

    @Test
    void aRouteChangeCorrectsWhatItCancelsWithOneAcknowledgement() {
        PredictedAction unfinished = this.receive(FIRST, 1);
        PredictedAction finished = this.receive(FIRST, 2);
        PredictedAction alsoUnfinished = this.receive(FIRST, 3);
        this.receipts.complete(finished, TestPacket.group(2));
        assertEquals(List.of(unfinished, finished, alsoUnfinished), this.receipts.unsettled());

        assertTrue(this.receipts.changeRoute(SECOND, TestPacket.group(50)));
        assertEquals(List.of(), this.receipts.unsettled());
        assertEquals(Completion.STALE, this.receipts.complete(unfinished, TestPacket.group(1)));
        assertEquals(Reception.STALE, this.receipts.receive(new PredictedAction(FIRST, 4, List.of())));
        this.receipts.complete(this.receive(SECOND, 4), TestPacket.group(4));
        this.assertWritten(change(2), change(50), ack(3), change(4), ack(4));
    }

    @Test
    void afterAResetNothingOldIsAcknowledgedAndNumbersStartAgain() {
        this.receipts.complete(this.receive(FIRST, 40), PacketGroup.EMPTY);
        PredictedAction unfinished = this.receive(FIRST, 41);
        this.receipts.complete(this.receive(FIRST, 42), TestPacket.group(42));

        assertTrue(this.receipts.resetRoute(SECOND, TestPacket.group(60)));
        PredictedAction restarted = this.receive(SECOND, 1);
        assertEquals(Completion.STALE, this.receipts.complete(unfinished, PacketGroup.EMPTY));
        this.receipts.complete(restarted, PacketGroup.EMPTY);
        this.assertWritten(ack(40), change(42), change(60), ack(1));
    }

    @Test
    void aRouteChangeWaitsInOrderForASlowClient() {
        this.transport.room = 0;
        this.output.tryAppend(TestPacket.group(100, 101, 102));
        PredictedAction old = this.receive(FIRST, 1);
        assertTrue(this.receipts.changeRoute(SECOND, TestPacket.group(50)));
        assertEquals(Completion.STALE, this.receipts.complete(old, TestPacket.group(1)));

        SessionRoute third = new SessionRoute(1, 1, 3);
        assertFalse(this.receipts.changeRoute(third, PacketGroup.EMPTY));
        assertEquals(SECOND, this.receipts.route());
        this.receipts.complete(this.receive(SECOND, 2), PacketGroup.EMPTY);

        this.transport.read(100);
        this.assertWritten(change(100), change(101), change(102), change(50), ack(1), ack(2));
        assertEquals(1, this.heardOfRoom.get());
        assertTrue(this.receipts.changeRoute(third, PacketGroup.EMPTY));
    }

    /** The actions of the new route use up the room, and only the change that was turned away can settle them. */
    @Test
    void aRouteChangeDoesNotWaitForRoomAmongTheActions() {
        this.transport.room = 0;
        this.output.tryAppend(TestPacket.group(100, 101, 102, 103));
        assertTrue(this.receipts.changeRoute(SECOND, TestPacket.group(50)));
        for (int sequence = 1; sequence <= CAPACITY; sequence++) {
            this.receive(SECOND, sequence);
        }
        SessionRoute third = new SessionRoute(1, 1, 3);
        assertFalse(this.receipts.changeRoute(third, PacketGroup.EMPTY));

        this.transport.read(100);
        this.transport.runTurns();
        assertEquals(1, this.heardOfRoom.get());
        assertTrue(this.receipts.changeRoute(third, PacketGroup.EMPTY));
        this.assertWritten(change(100), change(101), change(102), change(103), change(50), ack(3));
    }

    @Test
    void aRouteChangeDoesNotWaitForAClosedOutput() {
        this.transport.room = 0;
        this.output.tryAppend(TestPacket.group(100, 101, 102, 103));
        SessionRoute third = new SessionRoute(1, 1, 3);
        assertTrue(this.receipts.changeRoute(SECOND, TestPacket.group(50)));
        assertFalse(this.receipts.changeRoute(third, PacketGroup.EMPTY));

        this.output.close();
        this.transport.runTurns();
        assertEquals(1, this.heardOfRoom.get());
        assertTrue(this.receipts.changeRoute(third, PacketGroup.EMPTY));
        this.assertWritten();
    }

    @Test
    void endsWithTheOutput() {
        PredictedAction action = this.receive(FIRST, 1);
        this.output.close();
        this.transport.runTurns();
        assertEquals(List.of(), this.receipts.unsettled());
        assertEquals(Completion.STALE, this.receipts.complete(action, PacketGroup.EMPTY));
        assertEquals(Reception.CLOSED, this.receipts.receive(new PredictedAction(FIRST, 2, List.of())));
    }

    @Test
    void rejectsWhatCouldNeverBeSettled() {
        PredictedAction action = this.receive(FIRST, 1);
        // Four packets fit, but not with the acknowledgement.
        assertThrows(IllegalArgumentException.class,
                () -> this.receipts.complete(action, TestPacket.group(1, 2, 3, 4)));
        assertThrows(IllegalStateException.class, () -> this.receipts.receive(action));
        assertThrows(IllegalArgumentException.class, () -> new PredictedAction(FIRST, -1, List.of()));
        assertThrows(IllegalArgumentException.class, () -> this.receipts.resetRoute(SECOND, PacketGroup.EMPTY));

        assertEquals(Completion.ACCEPTED, this.receipts.complete(action, PacketGroup.EMPTY));
        this.assertWritten(ack(1));
    }

    /** A group that ends the protocol is turned away before it has a place, where it would block all that follow. */
    @Test
    void rejectsGroupsThatEndTheProtocolAndGoesOn() {
        PredictedAction action = this.receive(FIRST, 1);
        PacketGroup terminal = PacketGroup.ofSmall(new TestPacket(9, true));
        assertThrows(IllegalArgumentException.class, () -> this.receipts.complete(action, terminal));
        assertThrows(IllegalArgumentException.class, () -> this.receipts.changeRoute(SECOND, terminal));
        assertThrows(IllegalArgumentException.class, () -> this.receipts.resetRoute(SECOND, terminal));
        assertEquals(FIRST, this.receipts.route());

        assertEquals(Completion.ACCEPTED, this.receipts.complete(action, TestPacket.group(1)));
        this.assertWritten(change(1), ack(1));
    }

    /** Whichever thread comes last finds the whole prefix complete, and only one of them sends it. */
    @Test
    void resultsFromManyThreadsAreAcknowledgedInOrder() throws InterruptedException {
        int actions = 64;
        int rounds = 200;
        Random random = new Random(26);
        try (ExecutorService pool = Executors.newFixedThreadPool(4)) {
            try {
                for (int round = 0; round < rounds; round++) {
                    this.settleOnPool(pool, actions, random);
                }
            } finally {
                pool.shutdownNow();
            }
        }
    }

    private void settleOnPool(ExecutorService pool, int count, Random random) throws InterruptedException {
        // The client reads only once all results are in, so that its queue is still this thread's to run.
        TestTransport client = new TestTransport();
        PacketOutput roomy = PacketOutput.open(client, new OutputLimits(1024, 1 << 20, 1024, 1 << 20, Long.MAX_VALUE));
        PredictionReceipts busy = new PredictionReceipts(roomy, FIRST, count, () -> { });
        List<PredictedAction> actions = new ArrayList<>();
        List<Packet<?>> expected = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            int sequence = i * 3 + 1;
            PredictedAction action = new PredictedAction(FIRST, sequence, List.of());
            busy.receive(action);
            actions.add(action);
            expected.add(change(sequence));
            expected.add(ack(sequence));
        }

        Collections.shuffle(actions, random);
        CountDownLatch done = new CountDownLatch(count);
        for (PredictedAction action : actions) {
            pool.execute(() -> {
                busy.complete(action, TestPacket.group(action.sequence()));
                done.countDown();
            });
        }
        assertTrue(done.await(30, TimeUnit.SECONDS), "a result waited for another one");

        client.runTurns();
        assertEquals(expected, client.written);
    }

    /** The new level goes past the output, in which acknowledgements from two views of the old one wait. */
    @Test
    void forgettingDropsWhatWaitsInTheOutputFromEveryEarlierView() {
        this.transport.room = 0;
        this.receipts.complete(this.receive(FIRST, 1), PacketGroup.EMPTY);
        assertTrue(this.receipts.changeRoute(SECOND, PacketGroup.EMPTY));
        this.receipts.complete(this.receive(SECOND, 2), PacketGroup.EMPTY);

        SessionRoute third = new SessionRoute(1, 2, 3);
        this.receipts.forgetBefore(third);
        assertTrue(this.receipts.resetRoute(third, TestPacket.group(60)));
        this.receipts.complete(this.receive(third, 1), PacketGroup.EMPTY);
        this.transport.read(100);
        this.assertWritten(change(60), ack(1));
    }
}
