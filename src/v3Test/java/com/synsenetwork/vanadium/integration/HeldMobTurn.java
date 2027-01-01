package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.mob.TurnGate;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Holds one ordinary turn of one mob on its worker, once the turn has worked out a move and before it claims anything.
 * Counts the turns of the level's other mobs, which go on. The only class of the fixture that knows the gate of
 * {@code MobTurns}, which stays open unless {@link #install} replaces it.
 */
final class HeldMobTurn implements TurnGate {
    /** Shorter moves could not be told from the rounding of a client's positions. In blocks. */
    static final double MIN_MOVE = 0.01;

    /** More than the steps take that run meanwhile. After it the turn fails, and with it the server. */
    private static final long MAX_HOLD_SECONDS = 150;

    /**
     * The turn that is held.
     *
     * @param published where everyone has to see the mob until the release
     * @param planned   where the turn wants it, which nobody may see before
     */
    record Held(Thread worker, Vec3 published, Vec3 planned) {
    }

    private final UUID mob;
    private final AtomicReference<@Nullable Held> held = new AtomicReference<>();
    private final CountDownLatch released = new CountDownLatch(1);

    /** By mob, how many of its turns have worked out its next state. */
    private final Map<UUID, Integer> turns = new ConcurrentHashMap<>();

    /** Set by a worker that came with another turn of the mob while one was held. */
    private volatile boolean overlapped;

    /** @param mob whose first turn that moves it is held */
    HeldMobTurn(UUID mob) {
        this.mob = mob;
    }

    /** Before the mob is in the level, so that none of its turns is missed. Server thread. */
    void install(ServerLevel level) {
        WorldSimulation simulation = WorldSimulation.of(level);
        check(simulation != null, "Vanadium does not simulate " + level);
        simulation.mobs().setGate(this);
    }

    /** On the turn's worker. */
    @Override
    public void drafted(UUID mob, Vec3 published, Vec3 planned) {
        this.turns.merge(mob, 1, Integer::sum);
        if (!mob.equals(this.mob)) {
            return;
        }
        if (this.held.get() == null && published.distanceTo(planned) < MIN_MOVE) {
            return;
        }
        if (!this.held.compareAndSet(null, new Held(Thread.currentThread(), published, planned))) {
            if (this.released.getCount() != 0) {
                this.overlapped = true;
            }
            return;
        }

        try {
            check(this.released.await(MAX_HOLD_SECONDS, TimeUnit.SECONDS), "the held turn was not released");
        } catch (InterruptedException e) {
            throw new AssertionError("the held turn was interrupted", e);
        }
    }

    /** The turn that was held, or null if none has come yet. Any thread. */
    @Nullable Held held() {
        return this.held.get();
    }

    /** How many turns of a mob have worked out its next state. Any thread. */
    int turns(UUID mob) {
        return this.turns.getOrDefault(mob, 0);
    }

    /**
     * The turn still runs, and no other of its owner does, although the owner is signalled here. So this tempts the
     * pool into the overlap that it checks for. Any thread.
     */
    void checkHeldAlone() {
        Held current = Objects.requireNonNull(this.held.get(), "no turn is held");
        check(this.released.getCount() != 0, "the turn is released already");

        TurnHandle owner = null;
        List<TurnPool.RunningTurn> running = runningTurns();
        for (TurnPool.RunningTurn turn : running) {
            if (turn.thread() == current.worker) {
                owner = turn.handle();
            }
        }
        check(owner != null, "the held turn is none of a Vanadium worker, or has ended before its release");
        check(owner.signal(), "the owner of the held turn has retired");

        running = runningTurns();
        int turns = 0;
        for (TurnPool.RunningTurn turn : running) {
            if (turn.handle() == owner) {
                turns++;
            }
        }
        check(turns == 1, turns + " turns of the held mob run at the same time");
        check(!this.overlapped, "another turn of the held mob began");
    }

    private static List<TurnPool.RunningTurn> runningTurns() {
        VanadiumServer vanadium = VanadiumServer.instance();
        check(vanadium != null, "Vanadium has no server");
        return vanadium.turns().runningTurns();
    }

    /** Lets the turn go on. One that has not come yet will not be held. A second call does nothing. Any thread. */
    void release() {
        this.released.countDown();
    }
}
