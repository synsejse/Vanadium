package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.action.ReadyActions;
import com.synsenetwork.vanadium.action.ReadyActionsAccess;
import com.synsenetwork.vanadium.live.ClientView;
import com.synsenetwork.vanadium.live.Observation.PlayerPlaced;
import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.live.TestClient;
import com.synsenetwork.vanadium.live.Threads;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.player.MoveGate;
import com.synsenetwork.vanadium.player.MovementProgress;
import com.synsenetwork.vanadium.player.PlayerMovement;
import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Two players on TCP connections of their own walk between two ticks. The live player follows as soon as a turn has
 * worked the moves out, also while the other player's turn is held, and never ahead of what was sent before. A wall
 * that comes up in the meantime sends the player back once, and they go on from there, as they do after they have
 * rejoined.
 *
 * <p>The steps run at the end of a tick and let {@link ReadyActions} go on right there, as the server thread does
 * between two tasks. Vanilla's queue of packets has no part in what happens within a step.
 */
final class OrderedMoveChecks {
    private static final String WALKER = "OrderedWalker";
    private static final String HELD = "HeldWalker";

    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    /** In blocks from the floor, in the chunk 2, 5. All blocks that the moves depend on are in one section. */
    private static final Vec3 START = new Vec3(36.25, 0, 88.5);
    private static final Vec3 HELD_START = new Vec3(36.25, 0, 92.5);

    /** The second step from {@link #START} would end in it. */
    private static final BlockPos OBSTACLE = new BlockPos(37, 0, 88);

    /** In blocks along x. It adds up without rounding, so positions can be compared exactly. */
    private static final double STEP = 0.25;
    private static final int MOVES = 3;
    private static final double SLAB_HEIGHT = 0.5;

    private static final Duration LIMIT = Duration.ofSeconds(60);

    private static final Field AWAITED_POSITION =
            Reflection.field(ServerGamePacketListenerImpl.class, "awaitingPositionFromClient");

    /** Holds the turn of a player with the first move that it works out, until it is released. */
    private static final class HeldTurn implements MoveGate {
        private static final long MAX_HOLD_SECONDS = 60;

        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch released = new CountDownLatch(1);

        @Override
        public void solved(UUID player) {
            this.entered.countDown();
            try {
                check(this.released.await(MAX_HOLD_SECONDS, TimeUnit.SECONDS), "the held turn was not released");
            } catch (InterruptedException e) {
                throw new AssertionError("the held turn was interrupted", e);
            }
        }
    }

    private final MinecraftServer server;
    private final ServerLevel level;
    private final ReadyActions ready;
    private final Vec3 start;
    private final Vec3 heldStart;
    private final BlockPos obstacle;
    private final HeldTurn heldTurn = new HeldTurn();

    private TestClient client;
    private TestClient heldClient;

    /** From {@link #areOnline} on. */
    private ServerPlayer player;
    private ServerPlayer heldPlayer;

    /** Of the walker's first connection. */
    private @Nullable PlayerMovement firstMovement;

    /** From before the last walk, of each player. */
    private MovementProgress before;
    private MovementProgress heldBefore;

    /** What the walker is asked about came after this. */
    private long mark;

    OrderedMoveChecks(MinecraftServer server) {
        this.server = server;
        this.level = server.overworld();
        this.ready = ((ReadyActionsAccess) server).vanadium$readyActions();
        int groundY = this.level.getMinY() + GROUND_LAYERS;
        this.start = START.add(0, groundY, 0);
        this.heldStart = HELD_START.add(0, groundY, 0);
        this.obstacle = OBSTACLE.above(groundY);
    }

    void schedule(TickedChecks checks) {
        checks.then("ordered moves: connect two players", () -> {
            this.client = this.connect(WALKER);
            this.heldClient = this.connect(HELD);
        });
        checks.await("ordered moves: both are in the game", LIMIT, this::areOnline);

        this.scheduleStart(checks, "one player's turn is held");
        checks.then("ordered moves: one walks while the other's turn is held", this::walkBesideHeldTurn);
        checks.await("ordered moves: the tick doesn't wait for the held turn", LIMIT, this::isHeldPlayerThere);
        checks.then("ordered moves: release the turn", this.heldTurn.released::countDown);

        this.scheduleStart(checks, "a move keeps its place");
        checks.then("ordered moves: walk, click and walk", this::walkAroundClick);
        checks.await("ordered moves: the move behind the click came with the tick", LIMIT, () ->
                this.isConnected() && this.player.position().equals(this.afterSteps(2)));

        this.scheduleStart(checks, "a slab");
        checks.then("ordered moves: place a slab", () -> this.setObstacle(Blocks.STONE_SLAB));
        checks.then("ordered moves: step on the slab", this::walkOnSlab);
        checks.then("ordered moves: take the slab away", () -> this.setObstacle(Blocks.AIR));

        this.scheduleStart(checks, "a wall");
        checks.then("ordered moves: a wall comes up after the moves are worked out", this::walkIntoNewWall);
        checks.await("ordered moves: the client is sent back", LIMIT, () ->
                this.isConnected() && !this.corrections().isEmpty() && this.isConfirmed(this.player));
        checks.then("ordered moves: walk on from the correction", this::walkOnFromCorrection);
        checks.then("ordered moves: take the wall away", () -> this.setObstacle(Blocks.AIR));

        checks.then("ordered moves: the walker leaves", () -> {
            this.firstMovement = PlayerMovement.of(this.player);
            this.client.close();
        });
        checks.await("ordered moves: the walker is gone", LIMIT, () -> this.find(WALKER) == null);
        checks.then("ordered moves: the walker rejoins", () -> this.client = this.connect(WALKER));
        checks.await("ordered moves: the walker is back", LIMIT, this::areOnline);
        this.scheduleStart(checks, "the walker has rejoined");
        checks.then("ordered moves: walk after the rejoin", this::walkAfterRejoin);

        checks.then("ordered moves: disconnect the players", () -> {
            this.client.close();
            this.heldClient.close();
        });
    }

    private TestClient connect(String name) {
        return TestClient.connect(name, this.server.getPort(), this.server.registryAccess());
    }

    private @Nullable ServerPlayer find(String name) {
        return this.server.getPlayerList().getPlayers().stream()
                .filter(candidate -> candidate.getPlainTextName().equals(name)).findFirst().orElse(null);
    }

    private boolean areOnline() {
        ServerPlayer walker = this.find(WALKER);
        ServerPlayer held = this.find(HELD);
        if (!this.isConnected() || this.client.view().status() != ClientView.Status.READY
                || this.heldClient.view().status() != ClientView.Status.READY || walker == null || held == null) {
            return false;
        }

        this.player = walker;
        this.heldPlayer = held;
        return true;
    }

    /** Brings both players to their places, from where their moves need neither a tick nor terrain. */
    private void scheduleStart(TickedChecks checks, String next) {
        checks.then("ordered moves: to the start, as " + next, () -> {
            for (ServerPlayer each : List.of(this.player, this.heldPlayer)) {
                each.setGameMode(GameType.SURVIVAL);
                Vec3 spot = this.startOf(each);
                check(each.teleportTo(this.level, spot.x, spot.y, spot.z, Set.of(), 0, 0, false),
                        () -> each + " was not placed");
            }
        });
        checks.await("ordered moves: at the start, as " + next, LIMIT, () -> this.isConnected()
                && this.isAtStart(this.client, this.player) && this.isAtStart(this.heldClient, this.heldPlayer)
                && this.isTerrainCaptured());
    }

    private Vec3 startOf(ServerPlayer each) {
        return each == this.player ? this.start : this.heldStart;
    }

    /** Confirmed, too: until then the server ignores all moves. */
    private boolean isAtStart(TestClient itsClient, ServerPlayer each) {
        Vec3 spot = this.startOf(each);
        return each.position().equals(spot) && itsClient.view().placement().position().equals(spot)
                && this.isConfirmed(each) && each.connection.hasClientLoaded() && PlayerMovement.of(each) != null;
    }

    private boolean isConfirmed(ServerPlayer each) {
        return Reflection.get(AWAITED_POSITION, each.connection) == null;
    }

    /** Asks for the terrain, too. */
    private boolean isTerrainCaptured() {
        VanadiumServer vanadium = Objects.requireNonNull(VanadiumServer.instance(), "Vanadium has no server");
        WorldSimulation simulation = Objects.requireNonNull(WorldSimulation.of(this.level), "the simulation");
        Plan plan = vanadium.publications().newPlan();
        return simulation.columns().view(plan).section(SectionPos.blockToSectionCoord(this.obstacle.getX()),
                SectionPos.blockToSectionCoord(this.obstacle.getY()),
                SectionPos.blockToSectionCoord(this.obstacle.getZ())) != null;
    }

    private boolean isConnected() {
        this.client.view().checkConnected();
        this.heldClient.view().checkConnected();
        return true;
    }

    private void setObstacle(Block block) {
        check(this.level.setBlockAndUpdate(this.obstacle, block.defaultBlockState()), () -> block + " was not placed");
    }

    private Vec3 afterSteps(int steps) {
        return this.start.add(steps * STEP, 0, 0);
    }

    private static MovementProgress progress(ServerPlayer each) {
        return Objects.requireNonNull(PlayerMovement.of(each), "a player's moves get no turns").progress();
    }

    /** Each move is a client tick of its own. */
    private void walk() {
        this.before = progress(this.player);
        for (int i = 1; i <= MOVES; i++) {
            this.client.move(this.afterSteps(i), 0, 0, true);
        }
    }

    /** What the server thread does between two tasks, until the walker is there. */
    private void awaitWalkerAt(Vec3 end) {
        Threads.await(() -> {
            this.ready.runNext();
            return this.player.position().equals(end);
        }, () -> "the walker is at " + this.player.position() + " and not at " + end + " before the tick, with "
                + progress(this.player));
    }

    /** Waits for the turns alone, while the live player stays where they are. */
    private void awaitSolved(int moves) {
        Threads.await(() -> progress(this.player).solved() - this.before.solved() >= moves, () ->
                "turns did not work " + moves + " moves out: from " + this.before + " to " + progress(this.player));
    }

    /** Vanilla's search for blocks had no part in any of them. */
    private void checkApplied(int moves) {
        MovementProgress now = progress(this.player);
        check(now.applied() - this.before.applied() == moves && now.left() == this.before.left()
                        && now.unanswered() == this.before.unanswered() && now.stale() == this.before.stale()
                        && now.corrected() == this.before.corrected(),
                () -> "not all of " + moves + " moves were made with an answer: from " + this.before + " to " + now);
    }

    private void walkBesideHeldTurn() {
        Objects.requireNonNull(PlayerMovement.of(this.heldPlayer)).setGate(this.heldTurn);
        this.heldBefore = progress(this.heldPlayer);
        for (int i = 1; i <= MOVES; i++) {
            this.heldClient.move(this.heldStart.add(i * STEP, 0, 0), 0, 0, true);
        }
        Threads.await(this.heldTurn.entered, "the turn to hold did not come");

        this.walk();
        this.awaitWalkerAt(this.afterSteps(MOVES));
        this.checkApplied(MOVES);
        check(this.heldPlayer.position().equals(this.heldStart), "the held player moved without an answer or a tick");
    }

    /** With vanilla's own search, as the worker still owes the answers. */
    private boolean isHeldPlayerThere() {
        if (!this.isConnected() || !this.heldPlayer.position().equals(this.heldStart.add(MOVES * STEP, 0, 0))) {
            return false;
        }

        MovementProgress now = progress(this.heldPlayer);
        check(this.heldTurn.released.getCount() == 1 && now.solved() == this.heldBefore.solved()
                        && now.unanswered() - this.heldBefore.unanswered() == MOVES,
                () -> "the held player's moves had answers: from " + this.heldBefore + " to " + now);
        return true;
    }

    /** What the click does can depend on where the player is, so the next move may not come before it. */
    private void walkAroundClick() {
        this.before = progress(this.player);
        this.client.move(this.afterSteps(1), 0, 0, true);
        this.client.useItemOn(BlockPos.containing(this.start).below(), Direction.UP);
        this.client.move(this.afterSteps(2), 0, 0, true);
        this.awaitSolved(2);
        this.awaitWalkerAt(this.afterSteps(1));

        for (int i = 0; i < MOVES; i++) {
            this.ready.runNext();
        }
        check(this.player.position().equals(this.afterSteps(1)), "a move overtook the click before it");
    }

    private void walkOnSlab() {
        this.before = progress(this.player);
        Vec3 end = this.afterSteps(MOVES).add(0, SLAB_HEIGHT, 0);
        this.client.move(this.afterSteps(1), 0, 0, true);
        this.client.move(this.afterSteps(2).add(0, SLAB_HEIGHT, 0), 0, 0, true);
        this.client.move(end, 0, 0, true);
        this.awaitWalkerAt(end);
        this.checkApplied(MOVES);
    }

    /** The first move still counts, the second one is refused, and the third one came before the client knew that. */
    private void walkIntoNewWall() {
        this.mark = this.client.view().mark();
        this.walk();
        this.awaitSolved(MOVES);
        check(this.player.position().equals(this.start), "the live player moved on a worker");

        this.setObstacle(Blocks.STONE);
        Threads.await(() -> {
            this.ready.runNext();
            return progress(this.player).corrected() - this.before.corrected() == MOVES - 1;
        }, () -> "the wall did not stop the walker before the tick: from " + this.before + " to "
                + progress(this.player));
        check(progress(this.player).applied() == this.before.applied(), "an answer from before the wall was used");
        check(this.player.position().equals(this.afterSteps(1)),
                () -> "the walker is at " + this.player.position() + " beside the new wall");
    }

    private List<Vec3> corrections() {
        return this.client.view().since(this.mark, PlayerPlaced.class).stream()
                .map(placed -> placed.placement().position()).toList();
    }

    private void walkOnFromCorrection() {
        check(this.corrections().equals(List.of(this.afterSteps(1))),
                () -> "the client was sent to " + this.corrections());
        this.before = progress(this.player);
        Vec3 aside = this.afterSteps(1).add(0, 0, STEP);
        this.client.move(aside, 0, 0, true);
        this.awaitWalkerAt(aside);
        this.checkApplied(1);
    }

    private void walkAfterRejoin() {
        check(PlayerMovement.of(this.player) != this.firstMovement, "the new connection has the old one's moves");
        this.walk();
        this.awaitWalkerAt(this.afterSteps(MOVES));
        this.checkApplied(MOVES);
    }
}
