package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.VanadiumMod;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.live.ClientView;
import com.synsenetwork.vanadium.live.Observation;
import com.synsenetwork.vanadium.live.Observation.EntityMotion;
import com.synsenetwork.vanadium.live.Observation.EntityMoved;
import com.synsenetwork.vanadium.live.Observation.EntityRemoved;
import com.synsenetwork.vanadium.live.Observation.UnknownEntity;
import com.synsenetwork.vanadium.live.TestClient;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.mob.MobTurns;
import com.synsenetwork.vanadium.mob.TurnGate;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.animal.cow.Cow;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * The server thread is stopped at the end of a tick, and a cow goes on: its turns run and both clients get its moves.
 * Each move is held on its worker before it is published, and let go by another thread while the server thread stands
 * still, so nothing that was sent before can pass for it. Afterwards a turn is held while vanilla gets the cow back,
 * and another while the cow is removed: neither may send its move any more.
 */
final class HostPauseChecks {
    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    /** In blocks from the floor, in view of both players and far from the mobs of {@link IndependenceChecks}. */
    private static final Vec3 COW = new Vec3(40.5, 0, 4.5);

    /** In blocks per tick. It slides on for several turns, which stay in the section where it starts. */
    private static final Vec3 PUSH = new Vec3(0.9, 0, 0);

    /** Further than a cow strolls in a turn, and less than the first one after a push moves it. In blocks. */
    private static final double MIN_PUSHED_MOVE = PUSH.x / 2;

    /** What vanilla moves the cow by, in blocks. Short enough for a relative move. */
    private static final double VANILLA_MOVE = 0.5;

    private static final double SAME_PLACE = HeldMobTurn.MIN_MOVE / 2;

    /** How many moves the clients have to see while the server thread stands still. */
    private static final int PAUSED_MOVES = 2;

    /**
     * How long the server thread stands still at most. Together with vanilla's 15 s between two keep-alives it has to
     * stay below the 30 s after which a silent connection is closed.
     */
    private static final Duration PAUSE_LIMIT = Duration.ofSeconds(12);

    /** For one thing that has to happen during the pause. */
    private static final Duration OBSERVER_LIMIT = Duration.ofSeconds(5);

    private static final Duration TURN_LIMIT = Duration.ofSeconds(30);

    /** More than the steps take that run meanwhile. After it the turn fails, and with it the server. */
    private static final long MAX_HOLD_SECONDS = 150;

    /** Before {@link VanadiumMod#STOP_TURNS}, which waits for the held turn. */
    private static final Identifier RELEASE = Identifier.fromNamespaceAndPath("vanadium_host_pause_checks", "release");

    /**
     * A turn that has worked out a move and waits before it publishes it.
     *
     * @param published where everyone has to see the cow until the release
     * @param planned   where the turn wants it
     */
    private record Draft(Thread worker, Vec3 published, Vec3 planned, CountDownLatch released) {
        void release() {
            this.released.countDown();
        }
    }

    /** Holds the turns of one mob that move it far enough. Open until {@link #holdMovesFrom}. Any thread. */
    private static final class MoveGate implements TurnGate {
        private final UUID mob;
        private final AtomicInteger turns = new AtomicInteger();

        /** Held ones that nobody has taken yet. One at most, because a mob has one turn at a time. */
        private final BlockingQueue<Draft> drafts = new LinkedBlockingQueue<>();

        /** The next two are guarded by this. In blocks. */
        private double shortestMove = Double.POSITIVE_INFINITY;
        private @Nullable Draft last;

        private MoveGate(UUID mob) {
            this.mob = mob;
        }

        @Override
        public void drafted(UUID mob, Vec3 published, Vec3 planned) {
            if (!mob.equals(this.mob)) {
                return;
            }
            this.turns.incrementAndGet();

            Draft draft;
            synchronized (this) {
                if (published.distanceTo(planned) < this.shortestMove) {
                    return;
                }
                draft = new Draft(Thread.currentThread(), published, planned, new CountDownLatch(1));
                this.last = draft;
                this.drafts.add(draft);
            }

            try {
                check(draft.released.await(MAX_HOLD_SECONDS, TimeUnit.SECONDS), "a held turn was not released");
            } catch (InterruptedException e) {
                throw new AssertionError("a held turn was interrupted", e);
            }
        }

        synchronized void holdMovesFrom(double blocks) {
            this.shortestMove = blocks;
        }

        /** Holds no more turns, and lets go of the one that is held, also if nobody has taken it. */
        synchronized void open() {
            this.shortestMove = Double.POSITIVE_INFINITY;
            this.drafts.clear();
            if (this.last != null) {
                this.last.release();
            }
        }

        /** Fails if none comes. Not for the server thread. */
        Draft await() throws InterruptedException {
            Draft draft = this.drafts.poll(OBSERVER_LIMIT.toNanos(), TimeUnit.NANOSECONDS);
            check(draft != null, "the cow had no further move while the server thread stood still");
            return draft;
        }
    }

    private final MinecraftServer server;
    private final IndependenceChecks independence;
    private final ServerLevel level;
    private final Cow cow;
    private final int cowId;
    private final MoveGate gate;

    /** From the first step on, as the mobs. */
    private List<ClientView> views = List.of();
    private @Nullable MobTurns mobs;

    /** What the clients are asked about came after these, in the order of {@link #views}. */
    private final long[] marks = new long[2];

    /** The same for the packets of {@link #sendBarrier}. */
    private final long[] barriers = new long[2];

    /** The turn that the steps hold, or null before it comes. */
    private @Nullable Draft held;

    /** Whose turn was let go last. */
    private @Nullable TurnHandle releasedOwner;

    private int turnsBefore;

    HostPauseChecks(MinecraftServer server, IndependenceChecks independence) {
        this.server = server;
        this.independence = independence;
        this.level = server.overworld();
        this.cow = Objects.requireNonNull(EntityTypes.COW.create(this.level, EntitySpawnReason.COMMAND));
        this.cow.snapTo(COW.add(0, this.level.getMinY() + GROUND_LAYERS, 0), 0, 0);
        this.cowId = this.cow.getId();
        this.gate = new MoveGate(this.cow.getUUID());

        ServerLifecycleEvents.SERVER_STOPPING.addPhaseOrdering(RELEASE, VanadiumMod.STOP_TURNS);
        ServerLifecycleEvents.SERVER_STOPPING.register(RELEASE, _ -> this.release());
    }

    /** Lets the held turn go on and holds no other, also when the run has failed. Any number of times. */
    void release() {
        this.gate.open();
        if (this.mobs != null) {
            this.mobs.setGate(TurnGate.OPEN);
        }
    }

    /** After the steps of {@link IndependenceChecks}, whose clients it uses and whose gate it replaces. */
    void schedule(TickedChecks checks) {
        checks.then("add another cow", this::addCow);
        checks.await("the other cow has turns of its own and is in view", TURN_LIMIT, () ->
                this.gate.turns.get() > 0 && this.seenByAll(view -> view.entity(this.cowId) != null));

        this.pushAndHold(checks, "before the pause");
        checks.then("the cow moves on while the server thread stands still", this::pauseHost);

        this.scheduleHandback(checks);
        this.scheduleRemoval(checks);
        checks.then("open the gate for good", this::release);
    }

    /** A turn is held while vanilla gets the cow back: clients go on from the live cow, not from the held move. */
    private void scheduleHandback(TickedChecks checks) {
        this.pushAndHold(checks, "before the handback");
        this.awaitBarrier(checks, "before the handback");
        checks.then("give the cow back to vanilla", () -> {
            this.mark();
            this.cow.setNoAi(true);
        });
        checks.await("the clients hear where vanilla has the cow", TURN_LIMIT, () -> this.seenByAll(view ->
                this.findMove(view, _ -> true) != null));
        checks.then("release the turn that is too late for the handback", () -> {
            check(this.cow.position().equals(this.heldTurn().published()), "the live cow has an unpublished move");
            for (ClientView view : this.views) {
                EntityMoved first = Objects.requireNonNull(this.findMove(view, _ -> true));
                check(first.absolute() && isAt(first, this.cow.position()),
                        () -> "the handback began with " + first + " and not with " + this.cow.position());
            }
            this.releaseHeld();
        });
        this.awaitReleased(checks, "after the handback");

        checks.then("vanilla moves the cow", () -> {
            Vec3 live = this.cow.position();
            check(this.seenByAll(view -> this.findMove(view, move -> !isAt(move, live)) == null),
                    "a turn moved the cow after vanilla had it back");
            this.mark();
            this.cow.setPos(live.add(VANILLA_MOVE, 0, 0));
        });
        // A relative move only ends there if the client counts from the same position as vanilla.
        checks.await("vanilla's relative move ends in the right place", TURN_LIMIT, () -> this.seenByAll(view ->
                this.findMove(view, move -> !move.absolute() && isAt(move, this.cow.position())) != null));
    }

    /** A turn is held while the cow is removed: no client hears of the cow after its removal. */
    private void scheduleRemoval(TickedChecks checks) {
        checks.then("let the cow have turns again", () -> {
            this.turnsBefore = this.gate.turns.get();
            // The push that no turn has used would otherwise move it under vanilla.
            this.cow.setDeltaMovement(Vec3.ZERO);
            this.cow.setNoAi(false);
        });
        checks.await("the cow has turns again", TURN_LIMIT, () -> this.gate.turns.get() > this.turnsBefore);

        this.pushAndHold(checks, "before the removal");
        this.awaitBarrier(checks, "before the removal");
        checks.then("remove the cow", () -> {
            this.mark();
            this.cow.discard();
        });
        checks.await("the clients have removed the cow", TURN_LIMIT, () -> this.seenByAll(view ->
                view.find(this.markOf(view), EntityRemoved.class, removal -> removal.entity() == this.cowId) != null));
        checks.then("release the turn that is too late for the removal", this::releaseHeld);
        this.awaitReleased(checks, "after the removal");
        checks.then("nobody heard of the cow after its removal", () -> this.views.forEach(this::checkRemoved));
    }

    private void addCow() {
        this.views = this.independence.clients().stream().map(TestClient::view).toList();
        check(this.views.size() == this.marks.length, "the clients are not connected");

        WorldSimulation simulation = WorldSimulation.of(this.level);
        check(simulation != null, "Vanadium does not simulate " + this.level);
        this.mobs = simulation.mobs();
        this.mobs.setGate(this.gate);
        check(this.level.addFreshEntity(this.cow), "the cow was not added");
    }

    /** Afterwards the turn that the push moves is held, and the live cow is where that turn began. */
    private void pushAndHold(TickedChecks checks, String when) {
        checks.then("push the cow " + when, () -> {
            this.mark();
            this.held = null;
            this.gate.holdMovesFrom(MIN_PUSHED_MOVE);
            this.cow.push(PUSH);
        });
        checks.await("the pushed cow's turn is held " + when, TURN_LIMIT, () -> {
            if (this.held == null) {
                this.held = this.gate.drafts.poll();
            }
            return this.held != null && this.cow.position().equals(this.held.published());
        });
    }

    /**
     * Keeps the server thread here, at the end of a tick where it holds no lock, until the clients have seen the moves
     * or the time is over.
     */
    private void pauseHost() {
        Draft first = this.heldTurn();
        FutureTask<Void> observation = new FutureTask<>(() -> {
            this.observePause(first);
            return null;
        });
        Thread observer = Thread.ofPlatform().daemon().name("Host pause observer").unstarted(observation);
        try {
            observer.start();
            observation.get(PAUSE_LIMIT.toNanos(), TimeUnit.NANOSECONDS);
        } catch (ExecutionException e) {
            throw new AssertionError("the cow did not go on without the server thread", e.getCause());
        } catch (TimeoutException | InterruptedException e) {
            throw new AssertionError("the pause of the server thread ended before the clients saw the cow move", e);
        } finally {
            this.gate.open();
            observer.interrupt();
        }

        check(this.cow.position().equals(first.published()), "the live cow moved during the pause");
    }

    /**
     * On the observer's thread, which knows the clients and the gate, and nothing of the level. The next turn begins
     * with what the last one published, and is held itself until both clients have seen that.
     */
    private void observePause(Draft first) throws InterruptedException {
        this.checkUnseen(first);
        this.gate.holdMovesFrom(HeldMobTurn.MIN_MOVE);
        first.release();

        Draft last = first;
        int seenMoves = 0;
        while (seenMoves < PAUSED_MOVES) {
            Draft next = this.gate.await();
            // Otherwise the last one could not publish and its turn began again.
            if (!next.published().equals(last.published())) {
                check(next.published().equals(last.planned()), "the cow's published move is not the one it planned");
                Vec3 moved = next.published();
                for (ClientView view : this.views) {
                    view.await(this.markOf(view), EntityMoved.class, move -> move.entity() == this.cowId
                            && move.absolute() && isAt(move, moved), OBSERVER_LIMIT);
                }
                seenMoves++;
            }

            this.checkUnseen(next);
            last = next;
            next.release();
        }
    }

    private void checkUnseen(Draft draft) {
        check(this.seenByAll(view -> this.findMove(view, move -> isAt(move, draft.planned())) == null),
                "a client saw the cow's move before it was published");
    }

    private Draft heldTurn() {
        return Objects.requireNonNull(this.held, "no turn is held");
    }

    /** Lets go of the held turn, and notes its owner to see when it has ended. */
    private void releaseHeld() {
        this.releasedOwner = null;
        for (TurnPool.RunningTurn turn : runningTurns()) {
            if (turn.thread() == this.heldTurn().worker()) {
                this.releasedOwner = turn.handle();
            }
        }
        check(this.releasedOwner != null, "the held turn has ended before its release");
        this.gate.open();
    }

    /** Afterwards the clients have got whatever the released turn has sent. Its owner has retired and has no other. */
    private void awaitReleased(TickedChecks checks, String when) {
        checks.await("the released turn has ended " + when, TURN_LIMIT, () -> {
            for (TurnPool.RunningTurn turn : runningTurns()) {
                if (turn.handle() == this.releasedOwner) {
                    return false;
                }
            }
            return true;
        });
        this.awaitBarrier(checks, when);
    }

    private static List<TurnPool.RunningTurn> runningTurns() {
        return Objects.requireNonNull(VanadiumServer.instance(), "Vanadium has no server").turns().runningTurns();
    }

    /** Afterwards the clients have got everything that was sent to them before. */
    private void awaitBarrier(TickedChecks checks, String when) {
        checks.then("send a last packet " + when, this::sendBarrier);
        checks.await("the clients have the last packet " + when, TURN_LIMIT, () -> this.seenByAll(view ->
                view.find(this.barriers[this.views.indexOf(view)], EntityMotion.class, motion ->
                        motion.entity() == view.player()) != null));
    }

    /** Something that the server sends at no other time here: the velocity of the client's own player. */
    private void sendBarrier() {
        for (int i = 0; i < this.barriers.length; i++) {
            this.barriers[i] = this.views.get(i).mark();
        }
        for (ServerPlayer player : this.server.getPlayerList().getPlayers()) {
            player.connection.send(new ClientboundSetEntityMotionPacket(player.getId(), Vec3.ZERO));
        }
    }

    private void checkRemoved(ClientView view) {
        boolean removed = false;
        for (Observation observation : view.since(this.markOf(view), Observation.class)) {
            switch (observation) {
                case EntityRemoved removal when removal.entity() == this.cowId -> removed = true;
                case EntityMoved move when move.entity() == this.cowId ->
                        check(!removed && !isAt(move, this.heldTurn().planned()),
                                () -> "a client got the removed cow's " + move);
                case UnknownEntity unknown when unknown.entity() == this.cowId ->
                        throw new AssertionError("a client got a " + unknown.packet() + " of the removed cow");
                default -> {
                }
            }
        }
        check(removed && view.entity(this.cowId) == null, "a client still has the cow");
    }

    /** The cow's first such move since the mark, or null. */
    private @Nullable EntityMoved findMove(ClientView view, Predicate<EntityMoved> wanted) {
        return view.find(this.markOf(view), EntityMoved.class, move ->
                move.entity() == this.cowId && wanted.test(move));
    }

    private static boolean isAt(EntityMoved move, Vec3 position) {
        return move.position().distanceTo(position) < SAME_PLACE;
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
