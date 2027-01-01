package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.live.LiveServer;
import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.DisconnectionDetails;
import net.minecraft.network.PacketListener;
import net.minecraft.network.PacketProcessor;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.PacketType;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * The time between two ticks: chunk tasks of all dimensions and what players wait for share it. When the next tick is
 * already due, chunk tasks and what players sent hold it up only for a moment.
 */
final class BetweenTicksChecks {
    /** By the clock, so on a busy machine fewer tasks fit between two ticks, never more. */
    private static final long TASK_NANOS = 1_000_000;

    /** Far more than fit between two ticks. */
    private static final int TASKS = 400;

    /** Of the tasks, everybody gets at least so many between two ticks. */
    private static final int MIN_SHARE = 3;

    /** Vanadium's limit is 5 ms, and the last task may begin just before it is over. */
    private static final int LATE_TASKS = 6;

    /** Longer than the 50 ms from one tick to the next. */
    private static final long LATE_MILLIS = 120;

    /** Whoever sends the packets. */
    private static final class Sender implements PacketListener {
        @Override
        public PacketFlow flow() {
            return PacketFlow.SERVERBOUND;
        }

        @Override
        public ConnectionProtocol protocol() {
            return ConnectionProtocol.PLAY;
        }

        @Override
        public boolean isAcceptingMessages() {
            return true;
        }

        @Override
        public void onDisconnect(DisconnectionDetails details) {
        }
    }

    /** A packet that takes {@link #TASK_NANOS} to handle, and then adds its index to those that were handled. */
    private record Slow(int index, List<Integer> handled) implements Packet<Sender> {
        @Override
        public PacketType<? extends Packet<Sender>> type() {
            throw new IllegalStateException("never sent");
        }

        @Override
        public void handle(Sender listener) {
            work();
            this.handled.add(this.index);
        }
    }

    private final ServerLevel overworld;
    private final ServerLevel end;
    private int ticks;

    /** Tasks for somebody who joins. */
    private int forPlayers;
    private boolean isJoining = true;

    BetweenTicksChecks(ServerLevel overworld) {
        this.overworld = overworld;
        this.end = Objects.requireNonNull(overworld.getServer().getLevel(Level.END), "no End");
    }

    void schedule(TickedChecks checks) {
        // The first of them may still have been part of the sprint.
        checks.awaitAsync("between ticks: there is time between two ticks", 2, () -> {
            this.ticks++;
            return this.ticks == 2;
        });

        this.scheduleShares(checks);
        this.scheduleLateTasks(checks);
        this.scheduleFlood(checks);
        paced(checks, "between ticks: done", () -> System.out.println("BETWEEN_TICKS_CHECKS_PASSED"));
    }

    /** One tick of 50 ms with a wait after it. */
    private static void paced(TickedChecks checks, String label, Runnable action) {
        checks.awaitAsync(label, 1, () -> {
            action.run();
            return true;
        });
    }

    private void scheduleShares(TickedChecks checks) {
        AtomicInteger inOverworld = new AtomicInteger();
        AtomicInteger inEnd = new AtomicInteger();
        paced(checks, "between ticks: chunks load in two dimensions while somebody joins", () -> {
            addTasks(this.overworld, inOverworld);
            addTasks(this.end, inEnd);
            LiveServer.vanadium().spareTime().addUrgent(() -> {
                work();
                this.forPlayers++;
                return this.isJoining;
            });
        });
        paced(checks, "between ticks: everybody got their share, and the tick did not wait for the rest", () -> {
            this.isJoining = false;
            String shares = "overworld " + inOverworld + ", End " + inEnd + ", players " + this.forPlayers;
            System.out.println("BETWEEN_TICKS_SHARES " + shares);
            check(inOverworld.get() >= MIN_SHARE && inEnd.get() >= MIN_SHARE && this.forPlayers >= MIN_SHARE,
                    "somebody was left out: " + shares);
            check(inOverworld.get() + inEnd.get() < TASKS, "the tick waited: " + shares);
        });
        checks.awaitAsync("between ticks: the rest", 200, () -> inOverworld.get() == TASKS && inEnd.get() == TASKS);
    }

    /** @param done counts those of the level's new chunk tasks that have run */
    private static void addTasks(ServerLevel level, AtomicInteger done) {
        for (int i = 0; i < TASKS; i++) {
            level.getChunkSource().mainThreadProcessor.execute(() -> {
                work();
                done.incrementAndGet();
            });
        }
    }

    private static void work() {
        long until = System.nanoTime() + TASK_NANOS;
        while (System.nanoTime() < until) {
            Thread.onSpinWait();
        }
    }

    private void scheduleLateTasks(TickedChecks checks) {
        AtomicInteger done = new AtomicInteger();
        paced(checks, "between ticks: a tick takes too long while chunks load", () -> {
            addTasks(this.overworld, done);
            beLate();
        });
        paced(checks, "between ticks: the next one did not wait for them", () ->
                check(done.get() <= LATE_TASKS, "the next tick, already due, waited for " + done + " chunk tasks"));
        checks.awaitAsync("between ticks: the rest of them", 200, () -> done.get() == TASKS);
    }

    private static void beLate() {
        try {
            Thread.sleep(LATE_MILLIS);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private void scheduleFlood(TickedChecks checks) {
        List<Integer> handled = new ArrayList<>();
        paced(checks, "between ticks: players send more than can be handled before the next one", () -> {
            PacketProcessor processor = this.overworld.getServer().packetProcessor();
            Sender sender = new Sender();
            for (int i = 0; i < TASKS; i++) {
                processor.scheduleIfPossible(sender, new Slow(i, handled));
            }
        });
        paced(checks, "between ticks: it came anyway", () ->
                check(!handled.isEmpty() && handled.size() < TASKS,
                        handled.size() + " of " + TASKS + " packets were handled before the next tick"));
        checks.awaitAsync("between ticks: the rest of the packets", 200, () -> handled.size() == TASKS);
        paced(checks, "between ticks: they were handled in order", () ->
                check(handled.equals(IntStream.range(0, TASKS).boxed().toList()), "out of order: " + handled));
    }
}
