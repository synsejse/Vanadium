package com.synsenetwork.vanadium.session;

import com.synsenetwork.vanadium.session.PacketOutput.Admission;
import net.minecraft.network.protocol.Packet;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class PacketOutputTest {
    private static final long STALL_NANOS = 1_000;
    private static final OutputLimits LIMITS = new OutputLimits(4, 1 << 20, 4, 1 << 20, STALL_NANOS);

    private static final long GATHER_NANOS = 100;
    private static final OutputLimits GATHERING = new OutputLimits(8, 1 << 20, 4, 1 << 20, STALL_NANOS, GATHER_NANOS);

    private final TestTransport transport = new TestTransport();
    private final PacketOutput output = PacketOutput.open(this.transport, LIMITS);

    private static List<Packet<?>> packets(int... ids) {
        return TestPacket.group(ids).packets();
    }

    @Test
    void writesGroupsInOrderInOneTurnWithOneFlush() {
        assertEquals(Admission.ACCEPTED, this.output.tryAppend(TestPacket.group(1, 2)));
        assertEquals(Admission.ACCEPTED, this.output.tryAppend(TestPacket.group(3)));
        assertEquals(1, this.transport.turns.size(), "one turn at a time");
        assertEquals(List.of(), this.transport.written, "nothing is written by who appends");

        this.transport.runTurns();
        assertEquals(packets(1, 2, 3), this.transport.written);
        assertEquals(1, this.transport.flushes);
    }

    @Test
    void whatCanWaitAfterATurnSharesTheNextOne() {
        PacketOutput gathering = PacketOutput.open(this.transport, GATHERING);
        gathering.tryAppendSoon(TestPacket.group(1));
        assertEquals(1, this.transport.turns.size(), "nothing to wait for after a quiet time");
        this.transport.runTurns();

        gathering.tryAppendSoon(TestPacket.group(2));
        this.transport.now += GATHER_NANOS / 2;
        gathering.tryAppendSoon(TestPacket.group(3));
        assertEquals(0, this.transport.turns.size());
        assertEquals(1, this.transport.timers.size(), "one timer, however much is appended");

        this.transport.now += GATHER_NANOS / 2;
        this.transport.timers.remove().run();
        this.transport.runTurns();
        assertEquals(packets(1, 2, 3), this.transport.written);
        assertEquals(2, this.transport.flushes);
    }

    @Test
    void whatCannotWaitTakesAlongWhatCameBeforeIt() {
        PacketOutput gathering = this.openGathering();
        gathering.tryAppendSoon(TestPacket.group(1));
        gathering.tryAppend(TestPacket.group(2));
        gathering.tryAppendSoon(TestPacket.group(3));
        this.transport.runTurns();
        assertEquals(packets(1, 2, 3), this.transport.written);

        this.transport.timers.remove().run();
        assertEquals(0, this.transport.turns.size(), "the timer finds nothing left");
    }

    @Test
    void theEndOfTheStreamDoesNotWaitForTheTimer() {
        AtomicInteger finished = new AtomicInteger();
        PacketOutput gathering = this.openGathering();
        gathering.tryAppendSoon(TestPacket.group(1));
        gathering.tryFinish(TestPacket.group(2), finished::incrementAndGet);
        this.transport.runTurns();
        assertEquals(packets(1, 2), this.transport.written);
        assertEquals(1, finished.get());

        this.transport.timers.remove().run();
        this.transport.runTurns();
        assertEquals(1, finished.get());
    }

    @Test
    void whatCanWaitAndComesAtTheEndOfATurnGathers() {
        PacketOutput gathering = this.openGathering();
        gathering.tryAppend(TestPacket.group(1));
        this.transport.atTurnEnd = () -> gathering.tryAppendSoon(TestPacket.group(2));
        this.transport.runTurn();
        assertEquals(0, this.transport.turns.size());

        this.transport.timers.remove().run();
        this.transport.runTurns();
        assertEquals(packets(1, 2), this.transport.written);
    }

    @Test
    void whatIsLeftOfAShareDoesNotGatherAgain() {
        PacketOutput gathering = this.openGathering();
        for (int id = 1; id <= GATHERING.turnPackets() + 1; id++) {
            gathering.tryAppendSoon(TestPacket.group(id));
        }
        this.transport.timers.remove().run();
        this.transport.runTurn();
        assertEquals(packets(1, 2, 3, 4), this.transport.written);
        assertEquals(1, this.transport.turns.size());

        this.transport.runTurns();
        assertEquals(packets(1, 2, 3, 4, 5), this.transport.written);
    }

    /** What gathers is as good a reason to give up on a client as anything else. */
    @Test
    void aFullClientIsTimedWhenTheGatheringEnds() {
        PacketOutput gathering = this.openGathering();
        this.transport.room = 0;
        gathering.tryAppendSoon(TestPacket.group(1));
        this.transport.timers.remove().run();
        this.transport.runTurns();
        this.assertDisconnectsAfterStall(gathering);
    }

    @Test
    void anEventLoopThatIsShutDownWhileOthersGatherClosesTheOutput() {
        AtomicInteger told = new AtomicInteger();
        PacketOutput gathering = this.openGathering();
        gathering.onSpace(told::incrementAndGet);
        this.transport.rejects = true;
        gathering.tryAppendSoon(TestPacket.group(1));
        assertTrue(gathering.isClosed());
        assertEquals(1, told.get());
    }

    /** An output that has just had a turn, which wrote nothing. */
    private PacketOutput openGathering() {
        PacketOutput gathering = PacketOutput.open(this.transport, GATHERING);
        this.transport.read(Integer.MAX_VALUE);
        this.transport.runTurns();
        return gathering;
    }

    /** After the last append nothing else wakes the output. Whatever a timer and a turn missed would stay in it. */
    @Test
    void nothingThatGathersIsForgottenWhileTurnsRace() throws InterruptedException {
        int appenders = 4;
        int rounds = 2_000;
        try (ScheduledExecutorService loop = Executors.newSingleThreadScheduledExecutor();
             ExecutorService pool = Executors.newFixedThreadPool(appenders)) {
            try {
                CountDownLatch written = new CountDownLatch(appenders * rounds);
                PacketOutput busy = PacketOutput.open(new ScheduledTransport(loop, written),
                        new OutputLimits(appenders * rounds, 1 << 30, 3, 1 << 20, Long.MAX_VALUE, 1_000));
                for (int i = 0; i < appenders; i++) {
                    int appender = i;
                    pool.execute(() -> {
                        for (int round = 0; round < rounds; round++) {
                            PacketGroup group = TestPacket.group(round);
                            if (appender == 0 && round % 8 == 0) {
                                busy.tryAppend(group);
                            } else {
                                busy.tryAppendSoon(group);
                            }
                        }
                    });
                }
                assertTrue(written.await(30, TimeUnit.SECONDS),
                        () -> written.getCount() + " groups were never written");
            } finally {
                pool.shutdownNow();
                loop.shutdownNow();
            }
        }
    }

    /** A client that always reads, on an event loop with a clock. */
    private record ScheduledTransport(ScheduledExecutorService loop, CountDownLatch written)
            implements PacketTransport {
        @Override
        public void listen(Runnable ready) {
        }

        @Override
        public void execute(Runnable turn) {
            this.loop.execute(turn);
        }

        @Override
        public void schedule(Runnable task, long delayNanos) {
            this.loop.schedule(task, delayNanos, TimeUnit.NANOSECONDS);
        }

        @Override
        public long nanoTime() {
            return System.nanoTime();
        }

        @Override
        public boolean isOpen() {
            return true;
        }

        @Override
        public boolean isWritable() {
            return true;
        }

        @Override
        public void write(Packet<?> packet) {
            this.written.countDown();
        }

        @Override
        public void flush() {
        }

        @Override
        public void disconnect(long stalledNanos) {
            throw new AssertionError("The client was disconnected");
        }

        @Override
        public void detach() {
        }
    }

    @Test
    void refusesWholeGroupsAndTellsOfSpaceOnce() {
        AtomicInteger told = new AtomicInteger();
        this.output.onSpace(told::incrementAndGet);
        this.output.tryAppend(TestPacket.group(1, 2, 3));
        assertEquals(Admission.FULL, this.output.tryAppend(TestPacket.group(4, 5)));
        assertEquals(Admission.ACCEPTED, this.output.tryAppend(TestPacket.group(6)));

        this.transport.runTurns();
        assertEquals(packets(1, 2, 3, 6), this.transport.written);
        assertEquals(1, told.get());

        this.output.tryAppend(TestPacket.group(4, 5));
        this.transport.runTurns();
        assertEquals(packets(1, 2, 3, 6, 4, 5), this.transport.written);
        assertEquals(1, told.get(), "nobody was refused since");
    }

    @Test
    void countsRetainedBytes() {
        PacketGroup half = new PacketGroup(packets(1), LIMITS.queuedBytes() / 2);
        assertEquals(Admission.ACCEPTED, this.output.tryAppend(half));
        assertEquals(Admission.ACCEPTED, this.output.tryAppend(half));
        assertEquals(Admission.FULL, this.output.tryAppend(TestPacket.group(2)));

        this.transport.runTurns();
        assertEquals(Admission.ACCEPTED, this.output.tryAppend(TestPacket.group(2)));
    }

    @Test
    void rejectsGroupsThatNeverFitOrEndTheProtocol() {
        PacketGroup tooLong = TestPacket.group(1, 2, 3, 4, 5);
        PacketGroup tooLarge = new PacketGroup(packets(1), LIMITS.queuedBytes() + 1);
        PacketGroup terminal = PacketGroup.ofSmall(new TestPacket(1, true), new TestPacket(2));
        assertThrows(IllegalArgumentException.class, () -> this.output.tryAppend(tooLong));
        assertThrows(IllegalArgumentException.class, () -> this.output.tryAppend(tooLarge));
        assertThrows(IllegalArgumentException.class, () -> this.output.tryAppend(terminal));
        assertThrows(IllegalArgumentException.class, () -> this.output.tryFinish(terminal, () -> { }));
        assertThrows(IllegalArgumentException.class, () -> this.output.tryAppend(PacketGroup.EMPTY));
        assertEquals(0, this.transport.turns.size());
    }

    @Test
    void finishesAGroupWhenTheClientStopsReadingInsideIt() {
        this.transport.room = 1;
        this.output.tryAppend(TestPacket.group(1, 2));
        this.output.tryAppend(TestPacket.group(3));
        this.transport.runTurns();
        assertEquals(packets(1, 2), this.transport.written);

        this.transport.read(5);
        this.transport.runTurns();
        assertEquals(packets(1, 2, 3), this.transport.written);
    }

    @Test
    void letsOthersOfTheEventLoopGoBetweenItsTurns() {
        PacketOutput sharing = PacketOutput.open(this.transport, new OutputLimits(8, 1 << 20, 2, 1 << 20, 1));
        sharing.tryAppend(TestPacket.group(1));
        sharing.tryAppend(TestPacket.group(2));
        sharing.tryAppend(TestPacket.group(3));
        this.transport.turns.add(() -> this.transport.written.add(new TestPacket(100)));

        this.transport.runTurns();
        assertEquals(packets(1, 2, 100, 3), this.transport.written);
    }

    @Test
    void aStalledClientHoldsUpNobodyElse() {
        TestTransport healthy = new TestTransport();
        PacketOutput other = PacketOutput.open(healthy, LIMITS);
        this.transport.room = 0;
        PacketGroup shared = TestPacket.group(1, 2, 3, 4);
        this.output.tryAppend(shared);
        other.tryAppend(shared);
        this.transport.runTurns();
        healthy.runTurns();

        assertEquals(Admission.FULL, this.output.tryAppend(TestPacket.group(5)));
        assertEquals(Admission.ACCEPTED, other.tryAppend(TestPacket.group(5)));
        healthy.runTurns();
        assertEquals(List.of(), this.transport.written);
        assertEquals(packets(1, 2, 3, 4, 5), healthy.written);
    }

    @Test
    void disconnectsAClientThatReadsNothingForTooLong() {
        AtomicInteger told = new AtomicInteger();
        this.output.onSpace(told::incrementAndGet);
        this.transport.room = 0;
        this.output.tryAppend(TestPacket.group(1));
        this.transport.runTurns();
        this.output.tryAppend(TestPacket.group(2));
        this.transport.runTurns();
        assertEquals(1, this.transport.timers.size(), "one timer, however much is appended");

        this.transport.now += STALL_NANOS;
        this.transport.timers.remove().run();
        this.transport.runTurns();
        assertEquals(STALL_NANOS, this.transport.disconnectedAfterNanos);
        assertEquals(Admission.CLOSED, this.output.tryAppend(TestPacket.group(3)));
        assertEquals(1, told.get(), "listeners hear of the end");
        assertEquals(List.of(), this.transport.written);
    }

    @Test
    void readingInBetweenStartsTheStallAgain() {
        this.transport.room = 0;
        this.output.tryAppend(TestPacket.group(1));
        this.transport.runTurns();

        this.transport.now += STALL_NANOS - 1;
        this.transport.read(1);
        this.output.tryAppend(TestPacket.group(2));
        this.transport.runTurns();
        assertEquals(packets(1), this.transport.written);
        this.output.tryAppend(TestPacket.group(3));
        this.transport.runTurns();

        // The timer of the first stall comes in the second one.
        this.transport.now += 1;
        this.transport.timers.remove().run();
        this.transport.runTurns();
        assertEquals(-1, this.transport.disconnectedAfterNanos);
        assertEquals(1, this.transport.timers.size());

        this.transport.now += STALL_NANOS;
        this.transport.timers.remove().run();
        this.transport.runTurns();
        assertEquals(STALL_NANOS + 1, this.transport.disconnectedAfterNanos);
    }

    @Test
    void aStallThatBeginsWithTheLastPacketOfAShareIsTimed() {
        this.assertStallIsTimed(new OutputLimits(4, 1 << 20, 1, 1 << 20, STALL_NANOS));
    }

    @Test
    void aStallThatBeginsWithTheLastByteOfAShareIsTimed() {
        this.assertStallIsTimed(new OutputLimits(4, 1 << 20, 4, 1, STALL_NANOS));
    }

    /** @param limits with a share of one group */
    private void assertStallIsTimed(OutputLimits limits) {
        PacketOutput sharing = PacketOutput.open(this.transport, limits);
        this.transport.room = 1;
        sharing.tryAppend(TestPacket.group(1));
        sharing.tryAppend(TestPacket.group(2));
        this.transport.runTurn();
        assertEquals(packets(1), this.transport.written);
        assertEquals(1, this.transport.flushes, "what the client waits for is on its way");
        this.assertDisconnectsAfterStall(sharing);
    }

    /** The turn has looked at the empty queue for the last time, and is still the one that is scheduled. */
    @Test
    void aGroupThatComesAtTheEndOfATurnToAFullClientIsTimed() {
        this.transport.room = 1;
        this.output.tryAppend(TestPacket.group(1));
        this.transport.atTurnEnd =
                () -> assertEquals(Admission.ACCEPTED, this.output.tryAppend(TestPacket.group(2)));
        this.transport.runTurn();
        assertEquals(packets(1), this.transport.written);
        assertEquals(1, this.transport.turns.size(), "the group got a turn of its own");

        this.transport.runTurn();
        assertEquals(2, this.transport.flushes);
        this.assertDisconnectsAfterStall(this.output);
    }

    @Test
    void anEndThatWaitsForAFullClientIsTimed() {
        AtomicInteger finished = new AtomicInteger();
        this.transport.room = 0;
        this.output.tryFinish(TestPacket.group(1), finished::incrementAndGet);
        this.transport.runTurn();
        this.assertDisconnectsAfterStall(this.output);
        assertEquals(0, finished.get());
    }

    /** The stall has just begun: nothing runs until its timer does, and that ends the connection. */
    private void assertDisconnectsAfterStall(PacketOutput stalled) {
        assertEquals(0, this.transport.turns.size(), "a stalled output takes no turns");
        assertEquals(1, this.transport.timers.size());

        this.transport.now += STALL_NANOS;
        this.transport.timers.remove().run();
        this.transport.runTurns();
        assertEquals(STALL_NANOS, this.transport.disconnectedAfterNanos);
        assertTrue(stalled.isClosed());
    }

    @Test
    void finishWritesWhatCameBeforeAndThenRunsWhatFollows() {
        List<Integer> writtenBefore = new ArrayList<>();
        this.output.tryAppend(TestPacket.group(1));
        PacketGroup last = PacketGroup.ofSmall(new TestPacket(2), new TestPacket(3, true));
        assertEquals(Admission.ACCEPTED,
                this.output.tryFinish(last, () -> writtenBefore.add(this.transport.written.size())));
        assertEquals(Admission.CLOSED, this.output.tryAppend(TestPacket.group(4)));

        this.transport.runTurns();
        assertEquals(List.of(new TestPacket(1), new TestPacket(2), new TestPacket(3, true)), this.transport.written);
        assertEquals(List.of(3), writtenBefore);
        assertEquals(1, this.transport.detached);
        assertTrue(this.transport.isOpen(), "the connection goes on in another protocol");
    }

    /** One thread is suspended between the space it got and the queue, while another one ends the stream. */
    @Test
    void finishWaitsForAnAcceptedGroupThatIsNotInTheQueueYet() {
        AtomicInteger finished = new AtomicInteger();
        PacketGroup late = TestPacket.group(2);
        this.output.tryAppend(TestPacket.group(1));
        assertEquals(Admission.ACCEPTED, this.output.reserve(late, 0));
        assertEquals(Admission.ACCEPTED, this.output.tryFinish(TestPacket.group(3), finished::incrementAndGet));
        assertEquals(Admission.CLOSED, this.output.tryAppend(TestPacket.group(4)));
        assertEquals(Admission.CLOSED, this.output.tryFinish(PacketGroup.EMPTY, finished::incrementAndGet));

        this.transport.runTurn();
        assertEquals(packets(1), this.transport.written);
        assertEquals(0, finished.get());
        assertEquals(0, this.transport.turns.size(), "nobody spins for the suspended thread");
        assertEquals(0, this.transport.timers.size(), "the client is not to blame");

        this.output.enqueue(late);
        this.transport.runTurns();
        assertEquals(packets(1, 2, 3), this.transport.written);
        assertEquals(1, finished.get());

        this.transport.read(5);
        this.transport.runTurns();
        assertEquals(1, finished.get());
        assertEquals(packets(1, 2, 3), this.transport.written);
    }

    /** As above, but the group comes while the turn that did not find it ends. */
    @Test
    void finishSeesAGroupThatComesAtTheEndOfATurn() {
        AtomicInteger finished = new AtomicInteger();
        PacketGroup late = TestPacket.group(2);
        this.output.tryAppend(TestPacket.group(1));
        this.output.reserve(late, 0);
        this.output.tryFinish(PacketGroup.EMPTY, finished::incrementAndGet);
        this.transport.atTurnEnd = () -> this.output.enqueue(late);

        this.transport.runTurns();
        assertEquals(packets(1, 2), this.transport.written);
        assertEquals(1, finished.get());
    }

    /** One thread is suspended between its place in the queue and the group, and another one appends after it. */
    @Test
    void aGroupThatIsStillMissingHoldsBackWhatFollowsWithoutTurns() {
        PacketGroup late = TestPacket.group(2);
        this.output.tryAppend(TestPacket.group(1));
        long place = this.claim(this.output, late);
        this.output.tryAppend(TestPacket.group(3));
        this.transport.runTurn();
        assertEquals(packets(1), this.transport.written);
        assertEquals(2, this.output.queuedPackets());
        this.assertWaitsForTheMissingGroup(this.output);

        this.output.publishSoon(place, late);
        this.transport.runTurns();
        assertEquals(packets(1, 2, 3), this.transport.written);
        assertEquals(0, this.output.queuedPackets());
    }

    /** The turn that was due at once for the group behind it has come and gone. */
    @Test
    void aMissingGroupThatCanWaitDoesNotDelayWhatFollowsAgain() {
        PacketOutput gathering = this.openGathering();
        PacketGroup late = TestPacket.group(1);
        long place = this.claim(gathering, late);
        gathering.tryAppend(TestPacket.group(2));
        this.transport.runTurn();
        this.assertWaitsForTheMissingGroup(gathering);

        gathering.publishSoon(place, late);
        assertEquals(0, this.transport.timers.size(), "what follows has waited long enough");
        this.transport.runTurns();
        assertEquals(packets(1, 2), this.transport.written);
    }

    /** As above, but the group comes while the turn that did not get past it ends. */
    @Test
    void aMissingGroupThatComesAtTheEndOfATurnGetsAnother() {
        PacketOutput gathering = this.openGathering();
        PacketGroup late = TestPacket.group(2);
        gathering.tryAppend(TestPacket.group(1));
        long place = this.claim(gathering, late);
        gathering.tryAppend(TestPacket.group(3));
        this.transport.atTurnEnd = () -> gathering.publishSoon(place, late);
        this.transport.runTurn();
        assertEquals(packets(1), this.transport.written);
        assertEquals(1, this.transport.turns.size());

        this.transport.runTurns();
        assertEquals(packets(1, 2, 3), this.transport.written);
    }

    /** Two threads are suspended, and the later one goes on first. */
    @Test
    void eachMissingGroupLetsOutWhatFollowsUpToTheNext() {
        PacketOutput gathering = this.openGathering();
        PacketGroup first = TestPacket.group(1);
        PacketGroup second = TestPacket.group(3);
        long firstPlace = this.claim(gathering, first);
        gathering.tryAppend(TestPacket.group(2));
        long secondPlace = this.claim(gathering, second);
        gathering.tryAppend(TestPacket.group(4));
        this.transport.runTurns();

        gathering.publishSoon(firstPlace, first);
        this.transport.runTurns();
        assertEquals(packets(1, 2), this.transport.written);
        this.assertWaitsForTheMissingGroup(gathering);

        gathering.publishSoon(secondPlace, second);
        this.transport.runTurns();
        assertEquals(packets(1, 2, 3, 4), this.transport.written);
    }

    /** What gathers behind the missing group has no turn and no timer left when that group comes. */
    @Test
    void theTimerLeavesWhatIsHiddenToTheMissingGroup() {
        PacketOutput gathering = this.openGathering();
        PacketGroup late = TestPacket.group(1);
        long place = this.claim(gathering, late);
        gathering.tryAppendSoon(TestPacket.group(2));
        this.transport.now += GATHER_NANOS;
        this.transport.timers.remove().run();
        this.assertWaitsForTheMissingGroup(gathering);

        gathering.publishSoon(place, late);
        this.transport.runTurns();
        assertEquals(packets(1, 2), this.transport.written);
    }

    @Test
    void aMissingGroupKeepsItsSpace() {
        AtomicInteger told = new AtomicInteger();
        PacketGroup late = TestPacket.group(1, 2, 3);
        this.output.onSpace(told::incrementAndGet);
        long place = this.claim(this.output, late);
        this.output.tryAppend(TestPacket.group(4));
        assertEquals(Admission.FULL, this.output.tryAppend(TestPacket.group(5)));
        this.transport.runTurns();
        assertEquals(Admission.FULL, this.output.tryAppend(TestPacket.group(5)));
        assertEquals(0, told.get());

        this.output.publishSoon(place, late);
        this.transport.runTurns();
        assertEquals(1, told.get());
        assertEquals(Admission.ACCEPTED, this.output.tryAppend(TestPacket.group(5)));
        this.transport.runTurns();
        assertEquals(packets(1, 2, 3, 4, 5), this.transport.written);
    }

    @Test
    void finishWaitsForAMissingGroupAndWhatFollowsIt() {
        AtomicInteger finished = new AtomicInteger();
        PacketGroup late = TestPacket.group(1);
        long place = this.claim(this.output, late);
        this.output.tryAppend(TestPacket.group(2));
        this.output.tryFinish(TestPacket.group(3), finished::incrementAndGet);
        this.transport.runTurn();
        assertEquals(0, finished.get());
        this.assertWaitsForTheMissingGroup(this.output);

        this.output.publishSoon(place, late);
        this.transport.runTurns();
        assertEquals(packets(1, 2, 3), this.transport.written);
        assertEquals(1, finished.get());
    }

    @Test
    void closeDropsWhatAMissingGroupHoldsBack() {
        this.assertDropsMissingGroup(this.output::close);
    }

    @Test
    void aClosedConnectionDropsWhatAMissingGroupHoldsBack() {
        this.assertDropsMissingGroup(this.transport::closeConnection);
    }

    @Test
    void anEventLoopThatIsShutDownDropsWhatAMissingGroupHoldsBack() {
        this.assertDropsMissingGroup(() -> {
            this.transport.rejects = true;
            this.transport.read(5);
        });
    }

    private void assertDropsMissingGroup(Runnable end) {
        AtomicInteger told = new AtomicInteger();
        PacketGroup late = TestPacket.group(1);
        this.output.onSpace(told::incrementAndGet);
        long place = this.claim(this.output, late);
        this.output.tryAppend(TestPacket.group(2));
        this.transport.runTurns();

        end.run();
        this.transport.runTurns();
        assertEquals(1, told.get(), "the end does not wait for the missing group");
        assertFalse(this.output.queue.isEmpty());

        this.output.publishSoon(place, late);
        this.transport.runTurns();
        assertTrue(this.output.queue.isEmpty(), "nothing is kept");
        assertEquals(List.of(), this.transport.written);
        assertEquals(1, told.get(), "listeners hear of the end once");
    }

    /** Takes the space and the place of a group, as a thread does before it is suspended. */
    private long claim(PacketOutput appending, PacketGroup group) {
        assertEquals(Admission.ACCEPTED, appending.reserve(group, 0));
        return appending.queue.claim();
    }

    private void assertWaitsForTheMissingGroup(PacketOutput waiting) {
        assertEquals(0, this.transport.turns.size(), "nobody spins for the suspended thread");
        assertEquals(0, this.transport.timers.size(), "the client is not to blame");
        assertFalse(waiting.isStalled());
        assertFalse(waiting.queue.isEmpty());
    }

    @Test
    void closeEndsAFinishThatWaits() {
        this.assertEndsWaitingFinish(this.output::close);
    }

    @Test
    void aClosedConnectionEndsAFinishThatWaits() {
        this.assertEndsWaitingFinish(this.transport::closeConnection);
    }

    @Test
    void anEventLoopThatIsShutDownEndsAFinishThatWaits() {
        this.assertEndsWaitingFinish(() -> {
            this.transport.rejects = true;
            this.transport.read(5);
        });
    }

    private void assertEndsWaitingFinish(Runnable end) {
        AtomicInteger told = new AtomicInteger();
        AtomicInteger finished = new AtomicInteger();
        PacketGroup late = TestPacket.group(1);
        this.output.onSpace(told::incrementAndGet);
        this.output.reserve(late, 0);
        this.output.tryFinish(TestPacket.group(2), finished::incrementAndGet);
        this.transport.runTurns();

        end.run();
        this.transport.runTurns();
        this.output.enqueue(late);
        this.transport.runTurns();
        assertEquals(List.of(), this.transport.written);
        assertEquals(0, finished.get());
        assertEquals(1, told.get(), "listeners hear of the end once");
    }

    @Test
    void aFailedWriteEndsTheStreamWithoutWhatFollows() {
        AtomicInteger finished = new AtomicInteger();
        this.output.tryAppend(TestPacket.group(1, 2));
        this.output.tryFinish(TestPacket.group(3), finished::incrementAndGet);
        this.transport.duringWrite = () -> {
            throw new IllegalStateException("broken packet");
        };
        assertThrows(IllegalStateException.class, this.transport::runTurn);

        this.transport.runTurns();
        assertEquals(packets(1), this.transport.written);
        assertEquals(0, finished.get());
        assertEquals(1, this.transport.detached);
    }

    @Test
    void aConnectionThatClosesInsideTheLastGroupIsNotFinished() {
        AtomicInteger finished = new AtomicInteger();
        this.output.tryFinish(TestPacket.group(1), finished::incrementAndGet);
        this.transport.duringWrite = this.transport::closeConnection;
        this.transport.runTurns();
        assertEquals(0, finished.get());
        assertTrue(this.output.isClosed());
    }

    @Test
    void anInterruptedThreadAppendsAndFinishes() {
        AtomicInteger finished = new AtomicInteger();
        Thread.currentThread().interrupt();
        try {
            assertEquals(Admission.ACCEPTED, this.output.tryAppend(TestPacket.group(1)));
            assertEquals(Admission.ACCEPTED,
                    this.output.tryFinish(TestPacket.group(2), finished::incrementAndGet));
        } finally {
            assertTrue(Thread.interrupted(), "the interrupt is left to the caller");
        }

        this.transport.runTurns();
        assertEquals(packets(1, 2), this.transport.written);
        assertEquals(1, finished.get());
    }

    @Test
    void closeDropsWhatWaitsAndCanBeRepeated() {
        this.output.tryAppend(TestPacket.group(1));
        this.output.close();
        this.output.close();
        this.transport.runTurns();
        assertTrue(this.output.isClosed());
        assertEquals(List.of(), this.transport.written);
        assertEquals(Admission.CLOSED, this.output.tryAppend(TestPacket.group(2)));
    }

    @Test
    void aClosedConnectionClosesTheOutput() {
        this.transport.room = 0;
        this.output.tryAppend(TestPacket.group(1));
        this.transport.runTurns();
        this.transport.closeConnection();
        this.transport.runTurns();
        assertTrue(this.output.isClosed());
        assertEquals(List.of(), this.transport.written);
    }

    @Test
    void anEventLoopThatIsShutDownClosesTheOutput() {
        AtomicInteger told = new AtomicInteger();
        this.output.onSpace(told::incrementAndGet);
        this.transport.rejects = true;
        this.output.tryAppend(TestPacket.group(1));
        assertTrue(this.output.isClosed());
        assertEquals(1, told.get());
    }

    /** Turns run on a pool here, so nothing but the output itself keeps two of them apart. */
    @Test
    void manyThreadsAppendAndOnlyOneWrites() throws InterruptedException {
        int appenders = 4;
        int groups = 2_000;
        AtomicBoolean writing = new AtomicBoolean();
        AtomicBoolean overlapped = new AtomicBoolean();
        List<Packet<?>> written = new ArrayList<>();
        CountDownLatch finished = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(appenders + 2)) {
            PacketOutput busy = PacketOutput.open(new PooledTransport(pool, written, writing, overlapped),
                    new OutputLimits(8, 1 << 20, 3, 1 << 20, Long.MAX_VALUE));
            CountDownLatch appended = new CountDownLatch(appenders);
            for (int i = 0; i < appenders; i++) {
                int first = i * groups * 2;
                pool.execute(() -> {
                    for (int id = first; id < first + groups * 2; id += 2) {
                        while (busy.tryAppend(TestPacket.group(id, id + 1)) == Admission.FULL) {
                            Thread.onSpinWait();
                        }
                    }
                    appended.countDown();
                });
            }

            try {
                assertTrue(appended.await(30, TimeUnit.SECONDS), "a full output never had space again");
                while (busy.tryFinish(PacketGroup.EMPTY, finished::countDown) == Admission.FULL) {
                    Thread.onSpinWait();
                }
                assertTrue(finished.await(30, TimeUnit.SECONDS), "the end was never written");
            } finally {
                busy.close();
                pool.shutdownNow();
            }
        }

        assertFalse(overlapped.get(), "two turns at once");
        assertEquals(appenders * groups * 2, written.size());
        int[] next = new int[appenders];
        for (int i = 0; i < written.size(); i += 2) {
            int id = ((TestPacket) written.get(i)).id();
            int appender = id / (groups * 2);
            assertEquals(appender * groups * 2 + next[appender], id, "groups of one thread keep their order");
            assertEquals(new TestPacket(id + 1), written.get(i + 1), "nothing comes between the packets of a group");
            next[appender] += 2;
        }
    }

    /** The end comes at any point of the appends, and everything that was accepted is ahead of it. */
    @Test
    void finishRacesWithAppendsAndDropsNothingAccepted() throws InterruptedException {
        try (ExecutorService pool = Executors.newFixedThreadPool(4)) {
            try {
                for (int round = 0; round < 500; round++) {
                    finishDuringAppends(pool);
                }
            } finally {
                pool.shutdownNow();
            }
        }
    }

    private static void finishDuringAppends(ExecutorService pool) throws InterruptedException {
        int appenders = 2;
        List<Packet<?>> written = new ArrayList<>();
        AtomicInteger writtenAtEnd = new AtomicInteger(-1);
        AtomicInteger accepted = new AtomicInteger();
        CountDownLatch appending = new CountDownLatch(appenders);
        CountDownLatch done = new CountDownLatch(appenders + 1);
        try (PacketOutput ending = PacketOutput.open(
                new PooledTransport(pool, written, new AtomicBoolean(), new AtomicBoolean()),
                new OutputLimits(8, 1 << 20, 3, 1 << 20, Long.MAX_VALUE))) {
            for (int i = 0; i < appenders; i++) {
                int appender = i;
                pool.execute(() -> {
                    appending.countDown();
                    int id = appender;
                    Admission admission = ending.tryAppend(TestPacket.group(id));
                    while (admission != Admission.CLOSED) {
                        if (admission == Admission.ACCEPTED) {
                            accepted.incrementAndGet();
                            id += appenders;
                        }
                        admission = ending.tryAppend(TestPacket.group(id));
                    }
                    done.countDown();
                });
            }

            assertTrue(appending.await(30, TimeUnit.SECONDS), "nobody appends");
            Admission end = Admission.FULL;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (end == Admission.FULL && System.nanoTime() < deadline) {
                end = ending.tryFinish(PacketGroup.EMPTY, () -> {
                    writtenAtEnd.set(written.size());
                    done.countDown();
                });
            }
            assertEquals(Admission.ACCEPTED, end);
            assertTrue(done.await(30, TimeUnit.SECONDS), "the end was never written");
        }

        assertEquals(accepted.get(), writtenAtEnd.get());
        int[] next = {0, 1};
        for (Packet<?> packet : written) {
            int id = ((TestPacket) packet).id();
            assertEquals(next[id % appenders], id, "groups of one thread keep their order");
            next[id % appenders] += appenders;
        }
    }

    /** A client that always reads, with turns on any thread of a pool. */
    private record PooledTransport(ExecutorService pool, List<Packet<?>> written, AtomicBoolean writing,
            AtomicBoolean overlapped) implements PacketTransport {
        @Override
        public void listen(Runnable ready) {
        }

        @Override
        public void execute(Runnable turn) {
            this.pool.execute(turn);
        }

        @Override
        public void schedule(Runnable task, long delayNanos) {
            throw new AssertionError("the client never stalls");
        }

        @Override
        public long nanoTime() {
            return 0;
        }

        @Override
        public boolean isOpen() {
            return true;
        }

        @Override
        public boolean isWritable() {
            return true;
        }

        @Override
        public void write(Packet<?> packet) {
            if (!this.writing.compareAndSet(false, true)) {
                this.overlapped.set(true);
            }
            this.written.add(packet);
            this.writing.set(false);
        }

        @Override
        public void flush() {
        }

        @Override
        public void disconnect(long stalledNanos) {
            throw new AssertionError("the client never stalls");
        }

        @Override
        public void detach() {
        }
    }
}
