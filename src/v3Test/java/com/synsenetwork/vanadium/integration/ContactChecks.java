package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.VanadiumMod;
import com.synsenetwork.vanadium.live.ClientView;
import com.synsenetwork.vanadium.live.KnownEntity;
import com.synsenetwork.vanadium.live.Observation.EntityMoved;
import com.synsenetwork.vanadium.live.TestClient;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.mob.TurnGate;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.animal.cow.Cow;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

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
 * Two cows stand in the same place, where contact has no direction and both stay. One is pushed, and its turn is held
 * until the server thread stands still. Then both clients see the other one make way, which nobody but its own turns
 * can have moved, until the two no longer touch. Afterwards they are put together once more with the server thread
 * running, which must not push them as well.
 */
final class ContactChecks {
    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    /**
     * In blocks from the floor: in view of both players, wherever the other checks leave them, but further away than
     * {@link #IDLE_DISTANCE}.
     */
    private static final Vec3 COWS = new Vec3(68.5, 0, 8.5);

    /** Vanilla's distance to the nearest player from which a mob becomes idle, in blocks. */
    private static final double IDLE_DISTANCE = 32.0;

    /** An idle cow doesn't stroll, so nothing but pushes moves it. Vanilla's limit. */
    private static final int IDLE_TICKS = 100;

    /** In blocks per tick. */
    private static final Vec3 PUSH = new Vec3(0.2, 0, 0);

    /** Between the middles of the cows when they are put together again, in blocks. They are 0.9 wide. */
    private static final double TOUCHING = 0.5;

    private static final double SAME_PLACE = HeldMobTurn.MIN_MOVE / 2;

    /** How long the server thread stands still at most, which is more than both clients may take. */
    private static final Duration PAUSE_LIMIT = Duration.ofSeconds(12);

    /** For one client to see the cows apart. */
    private static final Duration OBSERVER_LIMIT = Duration.ofSeconds(5);

    private static final Duration TURN_LIMIT = Duration.ofSeconds(30);

    /** Before {@link VanadiumMod#STOP_TURNS}, which waits for the held turn. */
    private static final Identifier RELEASE = Identifier.fromNamespaceAndPath("vanadium_contact_checks", "release");

    private final IndependenceChecks independence;
    private final ServerLevel level;
    private final Vec3 spot;
    private final Cow pushed;
    private final Cow neighbour;

    /** In blocks. So far apart along an axis they don't touch. */
    private final double width;

    /** The one that is or was last installed. */
    private HeldMobTurn hold;

    /** From the first step on. */
    private List<ClientView> views = List.of();

    /** What the clients are asked about came after these, in the order of {@link #views}. */
    private final long[] marks = new long[2];

    ContactChecks(MinecraftServer server, IndependenceChecks independence) {
        this.independence = independence;
        this.level = server.overworld();
        this.spot = COWS.add(0, this.level.getMinY() + GROUND_LAYERS, 0);
        this.pushed = this.createCow();
        this.neighbour = this.createCow();
        this.width = this.pushed.getBbWidth();
        this.hold = new HeldMobTurn(this.pushed.getUUID());

        ServerLifecycleEvents.SERVER_STOPPING.addPhaseOrdering(RELEASE, VanadiumMod.STOP_TURNS);
        ServerLifecycleEvents.SERVER_STOPPING.register(RELEASE, _ -> this.hold.release());
    }

    private Cow createCow() {
        Cow cow = Objects.requireNonNull(EntityTypes.COW.create(this.level, EntitySpawnReason.COMMAND));
        cow.snapTo(this.spot, 0, 0);
        cow.setNoActionTime(IDLE_TICKS);
        return cow;
    }

    /** After {@link HostPauseChecks}, whose gate it replaces, with the clients of {@link IndependenceChecks}. */
    void schedule(TickedChecks checks) {
        checks.await("the cows' place ticks entities", TURN_LIMIT, () ->
                this.level.isPositionEntityTicking(this.pushed.blockPosition()));
        checks.then("add two cows in the same place", this::addCows);
        checks.await("both cows have turns of their own, and the clients see them there", TURN_LIMIT, () ->
                this.hold.turns(this.pushed.getUUID()) > 0 && this.hold.turns(this.neighbour.getUUID()) > 0
                        && this.seenByAll(view -> this.isAtSpot(view.entity(this.pushed.getId()))
                        && this.isAtSpot(view.entity(this.neighbour.getId()))));

        checks.then("push one of the cows", () -> {
            check(this.hold.held() == null, "a cow moved before anybody pushed it");
            this.mark();
            this.pushed.push(PUSH);
        });
        checks.await("the pushed cow's turn is held", TURN_LIMIT, () -> this.hold.held() != null);
        checks.then("the cows separate while the server thread stands still", this::pauseHost);
        checks.await("the live cows have followed", TURN_LIMIT, () -> !this.isTouching());

        this.scheduleHostContact(checks);

        checks.then("remove the cows", () -> {
            this.simulation().mobs().setGate(TurnGate.OPEN);
            this.pushed.discard();
            this.neighbour.discard();
        });
        checks.await("the clients have removed the cows", TURN_LIMIT, () -> this.seenByAll(view ->
                view.entity(this.pushed.getId()) == null && view.entity(this.neighbour.getId()) == null));
    }

    /** With its turn held, whatever changes the cow's velocity comes from the server thread. */
    private void scheduleHostContact(TickedChecks checks) {
        checks.then("push the cow again", () -> {
            this.hold = new HeldMobTurn(this.pushed.getUUID());
            this.hold.install(this.level);
            this.pushed.push(PUSH);
        });
        checks.await("the pushed cow's turn is held again", TURN_LIMIT, () -> this.hold.held() != null);
        checks.then("put the cows together", () -> {
            this.pushed.setPos(this.neighbour.position().add(TOUCHING, 0, 0));
            this.pushed.setDeltaMovement(Vec3.ZERO);
        });
        // Each step has a tick of its own, so both cows have been ticked in between.
        checks.then("the server thread leaves their contact to the turns", () -> {
            check(this.isTouching(), "the cows have separated before the server thread ticked them");
            check(this.pushed.getDeltaMovement().horizontalDistanceSqr() == 0.0,
                    () -> "the server thread has pushed a cow that has turns: " + this.pushed.getDeltaMovement());
            this.hold.release();
        });
        checks.await("the cows separate again", TURN_LIMIT, () -> !this.isTouching());
    }

    private void addCows() {
        this.views = this.independence.clients().stream().map(TestClient::view).toList();
        check(this.views.size() == this.marks.length, "the clients are not connected");
        check(this.level.getNearestPlayer(this.pushed, IDLE_DISTANCE) == null, "a player keeps the cows from idling");

        this.hold.install(this.level);
        check(this.level.addFreshEntity(this.pushed), "the first cow was not added");
        check(this.level.addFreshEntity(this.neighbour), "the second cow was not added");
    }

    /** Keeps the server thread here, at the end of a tick, until the clients have seen the cows apart. */
    private void pauseHost() {
        this.hold.checkHeldAlone();
        FutureTask<Void> observation = new FutureTask<>(this::observePause, null);
        Thread observer = Thread.ofPlatform().daemon().name("Contact observer").unstarted(observation);
        try {
            observer.start();
            observation.get(PAUSE_LIMIT.toNanos(), TimeUnit.NANOSECONDS);
        } catch (ExecutionException e) {
            throw new AssertionError("the cows did not separate without the server thread", e.getCause());
        } catch (TimeoutException | InterruptedException e) {
            throw new AssertionError("the pause of the server thread ended before the clients saw the cows apart", e);
        } finally {
            this.hold.release();
            observer.interrupt();
        }

        check(this.pushed.position().equals(this.spot) && this.neighbour.position().equals(this.spot),
                "a live cow moved during the pause");
    }

    /** On the observer's thread, which knows the clients and the gate, and nothing of the level. */
    private void observePause() {
        check(this.seenByAll(view -> view.find(this.markOf(view), EntityMoved.class, move ->
                this.isCow(move) && move.position().distanceTo(this.spot) >= SAME_PLACE) == null),
                "a client saw a cow move before the pushed one was released");

        this.hold.release();
        for (ClientView view : this.views) {
            view.await(this.markOf(view), EntityMoved.class, move -> move.absolute() && this.isCow(move)
                    && this.isApart(view), OBSERVER_LIMIT);
        }
    }

    /** As the client has the cows: they don't touch, and the one that nobody pushed has gone the other way. */
    private boolean isApart(ClientView view) {
        KnownEntity pushed = view.entity(this.pushed.getId());
        KnownEntity neighbour = view.entity(this.neighbour.getId());
        return pushed != null && neighbour != null
                && neighbour.position().x <= this.spot.x - HeldMobTurn.MIN_MOVE
                && pushed.position().x - neighbour.position().x >= this.width;
    }

    private boolean isCow(EntityMoved move) {
        return move.entity() == this.pushed.getId() || move.entity() == this.neighbour.getId();
    }

    /** False for null, which is a cow that the client doesn't have. */
    private boolean isAtSpot(@Nullable KnownEntity cow) {
        return cow != null && cow.position().distanceTo(this.spot) < SAME_PLACE;
    }

    /** As the server thread has the cows. */
    private boolean isTouching() {
        return this.pushed.getBoundingBox().intersects(this.neighbour.getBoundingBox());
    }

    private WorldSimulation simulation() {
        return Objects.requireNonNull(WorldSimulation.of(this.level), "Vanadium does not simulate the level");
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
