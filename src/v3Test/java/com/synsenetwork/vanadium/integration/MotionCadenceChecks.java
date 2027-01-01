package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.live.ClientView;
import com.synsenetwork.vanadium.live.KnownEntity;
import com.synsenetwork.vanadium.live.Observation.EntityMoved;
import com.synsenetwork.vanadium.live.TestClient;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.mob.StrollTrace;
import com.synsenetwork.vanadium.mob.TurnGate;
import com.synsenetwork.vanadium.turn.TurnClock;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.animal.cow.Cow;
import net.minecraft.world.phys.Vec3;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Predicate;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * A cow strolls and comes to rest while the server thread stands still. Both clients have to see it stop where its last
 * turn has put it, and may have heard of it only once per update interval of its type on the way.
 */
final class MotionCadenceChecks {
    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    /** In blocks from the floor, where {@link NavigationChecks} had its cow. */
    private static final Vec3 COW = new Vec3(68.5, 0, 8.5);

    /** In blocks along x. */
    private static final int STROLL_BLOCKS = 5;

    /** Less than the way, which may end a block before the target. In blocks. */
    private static final double MIN_WALK = 2.0;

    /** Vanilla's distance to the nearest player from which a mob becomes idle, in blocks. */
    private static final double IDLE_DISTANCE = 32.0;

    /** An idle cow begins no stroll of its own. Vanilla's limit. */
    private static final int IDLE_TICKS = 100;

    /** So many turns in the same place, one after the other, and the cow rests. */
    private static final int RESTING_TURNS = 5;

    private static final double SAME_PLACE = HeldMobTurn.MIN_MOVE / 2;

    /** How long the server thread stands still at most. The way takes about 3 s. */
    private static final Duration PAUSE_LIMIT = Duration.ofSeconds(12);

    /** For a client to see the cow at rest. */
    private static final Duration OBSERVER_LIMIT = Duration.ofSeconds(3);
    private static final long POLL_MILLIS = 5;

    private static final Duration TURN_LIMIT = Duration.ofSeconds(30);

    private final IndependenceChecks independence;
    private final ServerLevel level;
    private final Vec3 start;
    private final Cow cow;

    /** From {@link #addCow} on. */
    private StrollTrace stroll;
    private List<ClientView> views = List.of();

    /** What the clients are asked about came after these, in the order of {@link #views}. */
    private final long[] marks = new long[2];

    MotionCadenceChecks(MinecraftServer server, IndependenceChecks independence) {
        this.independence = independence;
        this.level = server.overworld();
        this.start = COW.add(0, this.level.getMinY() + GROUND_LAYERS, 0);
        this.cow = Objects.requireNonNull(EntityTypes.COW.create(this.level, EntitySpawnReason.COMMAND));
        this.cow.snapTo(this.start, 0, 0);
        this.cow.setNoActionTime(IDLE_TICKS);
    }

    /** After {@link NavigationChecks}, which leaves the place and the gate free, with the same clients. */
    void schedule(TickedChecks checks) {
        checks.await("cadence: the cow's place ticks entities", TURN_LIMIT, () ->
                this.level.isPositionEntityTicking(this.cow.blockPosition()));
        checks.then("cadence: add a cow", this::addCow);
        checks.await("cadence: the cow has turns of its own, and the clients see it", TURN_LIMIT, () ->
                this.stroll.isAdopted() && this.seenByAll(view -> this.isSeenAt(view, this.start)));

        checks.await("cadence: the cow strolls while the server thread stands still", TURN_LIMIT, () -> {
            check(this.cow.position().equals(this.start), "the cow moved before its stroll");
            long firstSlot = clock().slot();
            this.mark();
            if (!this.stroll.begin(STROLL_BLOCKS, 0)) {
                return false;
            }
            this.pauseHost(firstSlot);
            return true;
        });
        checks.await("cadence: the live cow has followed", TURN_LIMIT, () ->
                this.cow.position().distanceTo(this.stroll.steps().getLast().position()) < SAME_PLACE);

        checks.then("cadence: remove the cow", () -> {
            Objects.requireNonNull(WorldSimulation.of(this.level)).mobs().setGate(TurnGate.OPEN);
            this.cow.discard();
        });
        checks.await("cadence: the clients have removed the cow", TURN_LIMIT, () -> this.seenByAll(view ->
                view.entity(this.cow.getId()) == null));
    }

    private void addCow() {
        this.views = this.independence.clients().stream().map(TestClient::view).toList();
        check(this.views.size() == this.marks.length, "the clients are not connected");
        check(this.level.getNearestPlayer(this.cow, IDLE_DISTANCE) == null, "a player keeps the cow from idling");

        WorldSimulation simulation = Objects.requireNonNull(WorldSimulation.of(this.level),
                "Vanadium does not simulate the level");
        this.stroll = new StrollTrace(vanadium(), simulation, this.cow);
        check(this.level.addFreshEntity(this.cow), "the cow was not added");
    }

    /** Keeps the server thread here, at the end of a tick, until the clients have seen the cow come to rest. */
    private void pauseHost(long firstSlot) {
        int interval = this.cow.getType().updateInterval();
        FutureTask<Void> observation = new FutureTask<>(() -> {
            this.observePause(firstSlot, interval);
            return null;
        });
        Thread observer = Thread.ofPlatform().daemon().name("Motion cadence observer").unstarted(observation);
        try {
            observer.start();
            observation.get(PAUSE_LIMIT.toNanos(), TimeUnit.NANOSECONDS);
        } catch (ExecutionException e) {
            throw new AssertionError("the clients did not see the stroll as they should", e.getCause());
        } catch (TimeoutException | InterruptedException e) {
            throw new AssertionError("the pause of the server thread ended before the cow came to rest", e);
        } finally {
            observer.interrupt();
        }

        check(this.cow.position().equals(this.start), "the live cow moved during the pause");
    }

    /** On the observer's thread, which knows the clients and what the turns have published. */
    private void observePause(long firstSlot, int interval) throws InterruptedException {
        List<StrollTrace.Step> steps = this.stroll.steps();
        while (!this.isAtRest(steps)) {
            Thread.sleep(POLL_MILLIS);
            steps = this.stroll.steps();
        }

        Vec3 end = steps.getLast().position();
        for (ClientView view : this.views) {
            view.await(this.markOf(view), EntityMoved.class, move -> move.entity() == this.cow.getId()
                    && move.absolute() && move.position().distanceTo(end) < SAME_PLACE, OBSERVER_LIMIT);
        }

        // Counted in slots, because a busy machine misses some: as many intervals as have begun, and the one before.
        long most = (clock().slot() - firstSlot) / interval + 2;
        for (ClientView view : this.views) {
            int moves = 0;
            for (EntityMoved move : view.since(this.markOf(view), EntityMoved.class)) {
                if (move.entity() == this.cow.getId()) {
                    moves++;
                }
            }
            int seen = moves;
            check(seen <= most, () -> "a client got " + seen + " moves in " + most + " update intervals");
        }
    }

    private boolean isAtRest(List<StrollTrace.Step> steps) {
        if (steps.size() < RESTING_TURNS || steps.getLast().walking()) {
            return false;
        }

        Vec3 end = steps.getLast().position();
        for (StrollTrace.Step step : steps.subList(steps.size() - RESTING_TURNS, steps.size())) {
            if (!step.position().equals(end)) {
                return false;
            }
        }
        // Before the first turn of the stroll it stands, too.
        return end.distanceTo(this.start) >= MIN_WALK;
    }

    private boolean isSeenAt(ClientView view, Vec3 position) {
        KnownEntity seen = view.entity(this.cow.getId());
        return seen != null && seen.position().distanceTo(position) < SAME_PLACE;
    }

    private static VanadiumServer vanadium() {
        return Objects.requireNonNull(VanadiumServer.instance(), "Vanadium has no server");
    }

    private static TurnClock clock() {
        return vanadium().clock();
    }

    private void mark() {
        for (int i = 0; i < this.marks.length; i++) {
            this.marks[i] = this.views.get(i).mark();
        }
    }

    private long markOf(ClientView view) {
        return this.marks[this.views.indexOf(view)];
    }

    /** Whether it holds for both clients, which must be connected. */
    private boolean seenByAll(Predicate<ClientView> condition) {
        boolean seen = true;
        for (ClientView view : this.views) {
            view.checkConnected();
            seen &= condition.test(view);
        }
        return seen;
    }
}
