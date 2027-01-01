package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.VanadiumMod;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.generation.GenerationTurns.Step;
import com.synsenetwork.vanadium.live.ClientView;
import com.synsenetwork.vanadium.live.Observation;
import com.synsenetwork.vanadium.live.TestClient;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.runtime.CpuBudget;
import com.synsenetwork.vanadium.travel.RespawnAccess;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.PlayerSpawnFinder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.Ticket;
import net.minecraft.server.network.config.PrepareSpawnTask;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.TicketStorage;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RespawnAnchorBlock;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.level.storage.LevelData;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Respawns in parts of the Nether that nobody has seen, at negative coordinates and on the corner of four chunks. While
 * the generation is held the player stays dead, and the server and another player go on. A new respawn point beside
 * that one then counts at once. Searches for a place let go of their own chunks only. If the chunks can't be loaded,
 * the player is disconnected and can ask again. A disconnect lets go of the chunks. After the next login the player
 * respawns in the Nether, when the generation goes on.
 *
 * <p>With nothing held: an anchor loses one charge for two packets and none for the end credits, only one of two
 * players gets its last charge, and who has no respawn point any more comes to the world's spawn.
 */
final class RespawnChecks {
    private static final String NAME = "Phoenix";
    private static final String OTHER_NAME = "Mourner";

    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    /** On the ground of the Overworld, where both players are. Far from the other checks. */
    private static final int HOME_X = -5640;
    private static final int HOME_Z = -5640;

    /** In blocks. Within the chunk, so that the walk asks for no other terrain. */
    private static final double STEP = 0.5;

    /** Above the roof of the Nether, where there is always air. Each is at the corner of its chunk. */
    private static final int ROOF_Y = 128;
    private static final BlockPos ABANDONED = new BlockPos(-7200, ROOF_Y + 2, -7201);
    private static final BlockPos UNSEEN = new BlockPos(-9600, ROOF_Y + 2, -9601);
    private static final BlockPos SEARCHED = new BlockPos(-14400, ROOF_Y + 2, -14401);
    private static final BlockPos LOST = new BlockPos(-16800, ROOF_Y + 2, -16801);
    private static final BlockPos MISSING = new BlockPos(-12000, ROOF_Y + 2, -12001);

    /** On the roof below {@link #UNSEEN}. */
    private static final BlockPos ANCHOR = UNSEEN.atY(ROOF_Y);
    private static final int CHARGES = 2;

    /** Vanilla's for a forced respawn point, in blocks from the floor of the block. */
    private static final double FORCED_HEIGHT = 0.1;

    /** How far from an anchor vanilla sets a player down, in blocks between the centres along each axis. */
    private static final double ANCHOR_REACH = 1;

    /** In chunks. All tickets of a respawn are within, and those of a search with vanilla's radius of 10 blocks. */
    private static final int TICKET_RADIUS = 1;

    /** More than the steps take that run meanwhile. After it a held job fails, and with it the checks. */
    private static final long MAX_HOLD_SECONDS = 300;
    private static final Duration LIMIT = Duration.ofSeconds(60);

    /** Before {@link VanadiumMod#STOP_TURNS}, which waits for the held turns. */
    private static final Identifier RELEASE = Identifier.fromNamespaceAndPath("vanadium_respawn_checks", "release");

    private final MinecraftServer server;
    private final ServerLevel overworld;
    private final ServerLevel nether;
    private final BlockPos home;

    private final int backgroundWorkers = CpuBudget.detect().backgroundWorkers();
    private final AtomicInteger heldWorkers = new AtomicInteger();
    private final CountDownLatch released = new CountDownLatch(1);

    /** Holds that fail report to their futures. */
    private final List<CompletableFuture<Void>> held = new ArrayList<>();

    private @Nullable TestClient client;
    private @Nullable TestClient other;

    /** Who has died or seen the credits last, and what the client knew when it asked for a respawn. */
    private @Nullable ServerPlayer old;
    private long mark;

    /** The other player, when they have died as well. */
    private @Nullable ServerPlayer otherOld;
    private Vec3 otherTarget = Vec3.ZERO;

    RespawnChecks(MinecraftServer server) {
        this.server = server;
        this.overworld = server.overworld();
        this.nether = Objects.requireNonNull(server.getLevel(Level.NETHER), "the server has no Nether");
        this.home = new BlockPos(HOME_X, this.overworld.getMinY() + GROUND_LAYERS, HOME_Z);

        ServerLifecycleEvents.SERVER_STOPPING.addPhaseOrdering(RELEASE, VanadiumMod.STOP_TURNS);
        ServerLifecycleEvents.SERVER_STOPPING.register(RELEASE, _ -> this.released.countDown());
        ServerLifecycleEvents.SERVER_STOPPED.register(_ -> {
            close(this.client);
            close(this.other);
        });
    }

    private static void close(@Nullable TestClient client) {
        if (client != null) {
            client.close();
        }
    }

    void schedule(TickedChecks checks) {
        checks.then("respawns: connect two players", () -> {
            this.client = this.connect(NAME);
            this.other = this.connect(OTHER_NAME);
        });
        checks.await("respawns: both are in the game", LIMIT, () -> this.isReady() && this.isOtherReady());
        checks.then("respawns: bring them to the same place", () -> {
            this.goHome(this.player(NAME));
            this.goHome(this.player(OTHER_NAME));
        });
        checks.await("respawns: the terrain is there", LIMIT, () ->
                this.isReady() && this.isOtherReady() && this.overworld.isPositionEntityTicking(this.home)
                        && this.isLoginAreaLoaded());

        this.scheduleHold(checks);
        this.scheduleSearches(checks);
        this.scheduleFailure(checks);
        this.scheduleDisconnect(checks);
        this.scheduleAnchor(checks);
        this.scheduleCredits(checks);
        this.scheduleLastCharge(checks);
        this.scheduleMissing(checks);
        checks.then("respawns: disconnect", () -> {
            close(this.client);
            close(this.other);
        });
    }

    /** Only who respawns waits for the chunks there, and another respawn point doesn't need them. */
    private void scheduleHold(TickedChecks checks) {
        checks.then("held respawn: hold the generation", this::holdGeneration);
        checks.await("held respawn: no worker is left for it", LIMIT, () ->
                this.heldWorkers.get() == this.backgroundWorkers);
        checks.then("held respawn: the player dies", () -> this.die(forced(Level.NETHER, ABANDONED)));
        checks.then("held respawn: ask twice", this::askTwice);
        checks.await("held respawn: the chunks are asked for", LIMIT, () -> this.isWaitingFor(ABANDONED));
        checks.then("held respawn: the other player walks", () -> {
            this.otherTarget = this.player(OTHER_NAME).position().add(STEP, 0, 0);
            Objects.requireNonNull(this.other).move(this.otherTarget, 0, 0, true);
        });
        checks.await("held respawn: the server and the other player go on", LIMIT, () -> {
            this.checkWaitsFor(ABANDONED);
            return this.player(OTHER_NAME).position().equals(this.otherTarget);
        });
        checks.then("held respawn: change the respawn point", () -> {
            this.checkWaitsFor(ABANDONED);
            this.player(NAME).setRespawnPosition(forced(Level.OVERWORLD, this.home), false);
        });
        checks.await("held respawn: the player is at the new one", LIMIT, this::hasRespawned);
        checks.then("held respawn: once, and without the old chunks", () -> {
            check(this.released.getCount() > 0, "the generation has gone on");
            this.checkForcedAt(this.overworld, this.home);
            check(!this.hasTickets(ABANDONED), "the chunks of the old respawn point still have tickets");
        });
    }

    /** Each search has tickets of its own, and a cancellation doesn't wait for the chunks. */
    private void scheduleSearches(TickedChecks checks) {
        checks.then("held search: cancel two at the same place", () -> {
            check(this.released.getCount() > 0, "the generation has gone on");
            CompletableFuture<Vec3> first = PlayerSpawnFinder.findSpawn(this.nether, SEARCHED);
            CompletableFuture<Vec3> second = PlayerSpawnFinder.findSpawn(this.nether, SEARCHED);
            check(!first.isDone() && !second.isDone(), "a search has ended without chunks");

            first.cancel(false);
            check(this.hasTickets(SEARCHED), "the other search has lost its tickets");
            second.cancel(false);
            check(!this.hasTickets(SEARCHED), "a cancelled search keeps its tickets");
        });
    }

    /** The client can't ask again on the same death screen, so the player must not stay on it. */
    private void scheduleFailure(TickedChecks checks) {
        checks.await("failed respawn: the client has loaded", LIMIT, this::canDie);
        checks.then("failed respawn: the player dies", () -> this.die(forced(Level.NETHER, LOST)));
        checks.then("failed respawn: ask for a respawn", this::askTwice);
        ChunkPos chunk = ChunkPos.containing(LOST);
        checks.await("failed respawn: the chunks are asked for", LIMIT, () -> this.isWaitingFor(LOST)
                && this.nether.getChunkSource().chunkMap.getUpdatingChunkIfPresent(chunk.pack()) != null);
        // A tick later, in which the connection has asked for the futures of the chunks.
        checks.then("failed respawn: vanilla gives up on the chunks", () -> {
            this.checkWaitsFor(LOST);
            this.nether.getDataStorage().computeIfAbsent(TicketStorage.TYPE).removeTicketIf((ticket, pos) ->
                    isOwn(ticket) && ChunkPos.unpack(pos).getChessboardDistance(chunk) <= TICKET_RADIUS, null);
        });
        checks.await("failed respawn: the player is disconnected", LIMIT, () ->
                Objects.requireNonNull(this.client).view().status() == ClientView.Status.CLOSED
                        && this.server.getPlayerList().getPlayerByName(NAME) == null);
        checks.then("failed respawn: and hears why", () -> {
            IOException reason = Objects.requireNonNull(this.client).view().failure();
            check(reason != null && reason.getMessage().contains("can't load the place where you respawn"), () ->
                    "the client was disconnected for another reason: " + reason);
            this.client.close();
        });
        this.scheduleReturn(checks, "failed respawn");
        checks.then("failed respawn: ask for another place", () -> {
            this.player(NAME).setRespawnPosition(forced(Level.OVERWORLD, this.home), false);
            this.askTwice();
        });
        checks.await("failed respawn: the player respawns", LIMIT, this::hasRespawned);
        checks.then("failed respawn: where they should", () -> this.checkForcedAt(this.overworld, this.home));
    }

    /** What a connection has asked for goes with it, and the next one can ask again. */
    private void scheduleDisconnect(TickedChecks checks) {
        checks.await("disconnect: the client has loaded", LIMIT, this::canDie);
        checks.then("disconnect: the player dies again", () -> this.die(forced(Level.NETHER, UNSEEN)));
        checks.then("disconnect: ask for a respawn", this::askTwice);
        checks.await("disconnect: the chunks are asked for", LIMIT, () -> this.isWaitingFor(UNSEEN));
        checks.then("disconnect: leave the server", () -> {
            this.checkWaitsFor(UNSEEN);
            Objects.requireNonNull(this.client).close();
        });
        checks.await("disconnect: the player and the tickets are gone", LIMIT, () ->
                this.server.getPlayerList().getPlayerByName(NAME) == null && !this.hasTickets(UNSEEN));
        this.scheduleReturn(checks, "disconnect");
        checks.then("disconnect: ask again", this::askTwice);
        checks.await("disconnect: the chunks are asked for again", LIMIT, () -> this.isWaitingFor(UNSEEN));
        checks.then("disconnect: let the generation go on", () -> {
            this.checkWaitsFor(UNSEEN);
            this.released.countDown();
        });
        checks.await("disconnect: the player respawns", LIMIT, this::hasRespawned);
        checks.then("disconnect: where they should", () -> {
            this.held.forEach(job -> job.getNow(null));
            this.checkForcedAt(this.nether, UNSEEN);
        });
    }

    /** A new login of the player who has left while they were dead. */
    private void scheduleReturn(TickedChecks checks, String part) {
        checks.then(part + ": come back", () -> {
            check(!isWaiting(Objects.requireNonNull(this.old)), "the old connection still waits for a respawn");
            this.client = this.connect(NAME);
        });
        checks.await(part + ": the player is back", LIMIT, this::isReady);
        checks.then(part + ": still dead", () -> {
            this.old = this.player(NAME);
            check(this.old.isDeadOrDying(), "the player was brought to life without asking");
        });
    }

    private void scheduleAnchor(TickedChecks checks) {
        checks.await("anchor: the client has loaded", LIMIT, this::canDie);
        checks.then("anchor: place it", () -> {
            check(this.nether.setBlockAndUpdate(ANCHOR, Blocks.RESPAWN_ANCHOR.defaultBlockState()
                    .setValue(RespawnAnchorBlock.CHARGE, CHARGES)), "the anchor was not placed");
            this.goHome(this.player(NAME));
        });
        this.awaitUnloaded(checks, "anchor");
        checks.then("anchor: the player dies", () -> this.die(this.atAnchor()));
        checks.then("anchor: ask twice", this::askTwice);
        checks.await("anchor: the player respawns", LIMIT, this::hasRespawned);
        checks.then("anchor: beside it, for one charge", () -> this.checkAtAnchor(CHARGES - 1));
    }

    private void scheduleCredits(TickedChecks checks) {
        checks.then("credits: go home", () -> this.goHome(this.player(NAME)));
        this.awaitUnloaded(checks, "credits");
        checks.then("credits: the player sees them", () -> {
            this.old = this.player(NAME);
            this.old.showEndCredits();
            check(this.old.wonGame && this.old.isRemoved(), "the player is still in the level");
        });
        checks.then("credits: ask twice", this::askTwice);
        checks.await("credits: the player returns", LIMIT, this::hasRespawned);
        checks.then("credits: to the anchor, which keeps its charge", () -> {
            check(!this.player(NAME).wonGame, "the credits are not over");
            this.checkAtAnchor(CHARGES - 1);
        });
    }

    /** Both wait for the same chunks. The charge goes to one of them, and the other one looks for a place again. */
    private void scheduleLastCharge(TickedChecks checks) {
        checks.then("last charge: go home", () -> this.goHome(this.player(NAME)));
        this.awaitUnloaded(checks, "last charge");
        checks.await("last charge: the other client has loaded", LIMIT, this::isOtherReady);
        checks.then("last charge: both players die", () -> {
            this.die(this.atAnchor());
            this.otherOld = this.player(OTHER_NAME);
            kill(this.otherOld, this.atAnchor());
        });
        checks.then("last charge: both ask", () -> {
            this.askTwice();
            Objects.requireNonNull(this.other).respawn();
        });
        checks.await("last charge: both respawn", LIMIT, () -> this.hasRespawned()
                && this.player(OTHER_NAME) != this.otherOld && this.isOtherReady());
        checks.then("last charge: one beside the anchor, one around the world's spawn", () -> {
            ServerPlayer player = this.player(NAME);
            ServerPlayer otherPlayer = this.player(OTHER_NAME);
            boolean isFirst = player.level() == this.nether;
            this.checkRespawnedOnce();
            this.checkBesideAnchor(isFirst ? player : otherPlayer, 0);
            this.checkAroundWorldSpawn(isFirst ? otherPlayer : player);
        });
    }

    /** Without a bed or an anchor at the respawn point, as after somebody has broken it. */
    private void scheduleMissing(TickedChecks checks) {
        checks.await("missing bed: the client has loaded", LIMIT, this::canDie);
        checks.then("missing bed: the player dies", () -> this.die(new ServerPlayer.RespawnConfig(
                LevelData.RespawnData.of(Level.NETHER, MISSING, 0, 0), false)));
        checks.then("missing bed: ask twice", this::askTwice);
        checks.await("missing bed: the player respawns", LIMIT, this::hasRespawned);
        checks.then("missing bed: around the world's spawn", () -> {
            this.checkRespawnedOnce();
            this.checkAroundWorldSpawn(this.player(NAME));
            check(!this.hasTickets(MISSING), "the chunks of the missing respawn point still have tickets");
        });
    }

    private void awaitUnloaded(TickedChecks checks, String part) {
        checks.await(part + ": the chunks at the anchor are unloaded", LIMIT, () -> this.canDie()
                && ChunkPos.rangeClosed(ChunkPos.containing(ANCHOR), TICKET_RADIUS).allMatch(pos ->
                this.nether.getChunkSource().chunkMap.getUpdatingChunkIfPresent(pos.pack()) == null));
    }

    private TestClient connect(String name) {
        return TestClient.connect(name, this.server.getPort(), this.server.registryAccess());
    }

    private ServerPlayer player(String name) {
        return Objects.requireNonNull(this.server.getPlayerList().getPlayerByName(name), name);
    }

    private boolean isReady() {
        return this.isReady(NAME, this.client);
    }

    private boolean isOtherReady() {
        return this.isReady(OTHER_NAME, this.other) && this.player(OTHER_NAME).connection.hasClientLoaded();
    }

    /** Whether the client has its place and chunks where the server has the player. */
    private boolean isReady(String name, @Nullable TestClient client) {
        ClientView view = Objects.requireNonNull(client, "nobody has connected").view();
        view.checkConnected();
        ServerPlayer player = this.server.getPlayerList().getPlayerByName(name);
        return player != null && view.status() == ClientView.Status.READY
                && view.placement().position().equals(player.position());
    }

    /** Nothing hurts a player before their client says that it has loaded. */
    private boolean canDie() {
        return this.isReady() && this.player(NAME).connection.hasClientLoaded();
    }

    /** The player logs in twice while the generation is held, and each login waits for all of these chunks. */
    private boolean isLoginAreaLoaded() {
        return ChunkPos.rangeClosed(ChunkPos.containing(this.home), PrepareSpawnTask.PREPARE_CHUNK_RADIUS)
                .allMatch(pos -> this.overworld.getChunkSource().getChunkNow(pos.x(), pos.z()) != null);
    }

    private void goHome(ServerPlayer player) {
        // Nobody is kicked for floating in creative mode.
        player.setGameMode(GameType.CREATIVE);
        Vec3 to = Vec3.atBottomCenterOf(this.home);
        check(player.teleportTo(this.overworld, to.x, to.y, to.z, Set.of(), 0, 0, false), "a player was not placed");
    }

    private static ServerPlayer.RespawnConfig forced(ResourceKey<Level> dimension, BlockPos pos) {
        return new ServerPlayer.RespawnConfig(LevelData.RespawnData.of(dimension, pos, 0, 0), true);
    }

    private ServerPlayer.RespawnConfig atAnchor() {
        return new ServerPlayer.RespawnConfig(LevelData.RespawnData.of(Level.NETHER, ANCHOR, 0, 0), false);
    }

    private void die(ServerPlayer.RespawnConfig respawnPoint) {
        ServerPlayer player = this.player(NAME);
        kill(player, respawnPoint);
        this.old = player;
    }

    private static void kill(ServerPlayer player, ServerPlayer.RespawnConfig respawnPoint) {
        player.setRespawnPosition(respawnPoint, false);
        player.kill(player.level());
        check(player.isDeadOrDying(), "a player has survived");
    }

    /** As with the button on the death screen. */
    private void askTwice() {
        TestClient asking = Objects.requireNonNull(this.client);
        this.mark = asking.view().mark();
        asking.respawn();
        asking.respawn();
    }

    private static boolean isWaiting(ServerPlayer player) {
        return ((RespawnAccess) player.connection).vanadium$respawn().isWaiting();
    }

    private boolean isWaitingFor(BlockPos respawnPoint) {
        return isWaiting(this.player(NAME)) && this.hasTickets(respawnPoint);
    }

    /** The player is as dead as before, because the chunk isn't there. */
    private void checkWaitsFor(BlockPos respawnPoint) {
        this.held.forEach(job -> job.getNow(null));
        check(this.released.getCount() > 0, "the generation has gone on");
        check(this.isWaitingFor(respawnPoint), "the player doesn't wait for the respawn point");
        check(this.player(NAME) == this.old && this.old.isDeadOrDying(), "the player has respawned too early");
        ChunkPos chunk = ChunkPos.containing(respawnPoint);
        check(this.nether.getChunkSource().getChunkNow(chunk.x(), chunk.z()) == null,
                "the chunk is there while all background workers are held");
    }

    private boolean hasRespawned() {
        return this.player(NAME) != this.old && this.isReady();
    }

    private void checkRespawnedOnce() {
        ServerPlayer player = this.player(NAME);
        check(player.isAlive() && !isWaiting(player), "the player is dead or waits for another respawn");
        check(player.level().getEntity(player.getUUID()) == player, "the level has another player");
        int placed = Objects.requireNonNull(this.client).view().since(this.mark, Observation.PlayerPlaced.class).size();
        check(placed == 1, () -> "the client was placed " + placed + " times");
    }

    private void checkForcedAt(ServerLevel level, BlockPos respawnPoint) {
        this.checkRespawnedOnce();
        ServerPlayer player = this.player(NAME);
        Vec3 expected = Vec3.atBottomCenterOf(respawnPoint).add(0, FORCED_HEIGHT, 0);
        check(player.level() == level && player.position().equals(expected), () ->
                "the player is at " + player.position() + " and not at " + expected);
    }

    private void checkAtAnchor(int charges) {
        this.checkRespawnedOnce();
        this.checkBesideAnchor(this.player(NAME), charges);
    }

    private void checkBesideAnchor(ServerPlayer player, int charges) {
        Vec3 distance = player.position().subtract(Vec3.atBottomCenterOf(ANCHOR));
        check(player.level() == this.nether && Math.abs(distance.x) <= ANCHOR_REACH
                && Math.abs(distance.z) <= ANCHOR_REACH, () -> "the player is not at the anchor: " + distance);
        int left = this.nether.getBlockState(ANCHOR).getValue(RespawnAnchorBlock.CHARGE);
        check(left == charges, () -> "the anchor has " + left + " charges and not " + charges);
    }

    private void checkAroundWorldSpawn(ServerPlayer player) {
        BlockPos spawn = this.server.getRespawnData().pos();
        int radius = this.overworld.getGameRules().get(GameRules.RESPAWN_RADIUS);
        BlockPos at = player.blockPosition();
        check(player.level() == this.server.findRespawnDimension()
                && Math.abs(at.getX() - spawn.getX()) <= radius
                && Math.abs(at.getZ() - spawn.getZ()) <= radius, () ->
                "the player is at " + at + ", and not around " + spawn);
        check(player.getRespawnConfig() == null, "the player keeps the missing respawn point");
    }

    /** Vanilla's types of tickets are registered, and those of a respawn or a search aren't. */
    private static boolean isOwn(Ticket ticket) {
        return BuiltInRegistries.TICKET_TYPE.getKey(ticket.getType()) == null;
    }

    private boolean hasTickets(BlockPos respawnPoint) {
        TicketStorage storage = this.nether.getDataStorage().computeIfAbsent(TicketStorage.TYPE);
        return ChunkPos.rangeClosed(ChunkPos.containing(respawnPoint), TICKET_RADIUS)
                .flatMap(pos -> storage.getTickets(pos.pack()).stream()).anyMatch(RespawnChecks::isOwn);
    }

    /** Takes all background workers, so that no terrain of the Nether is generated until the release. */
    private void holdGeneration() {
        VanadiumServer vanadium = Objects.requireNonNull(VanadiumServer.instance(), "Vanadium has no server");
        for (int i = 0; i < this.backgroundWorkers; i++) {
            // Handed over only once the server stops, which is after the release.
            this.held.add(vanadium.generation().run(Step.TERRAIN, this::awaitRelease, Runnable::run));
        }
    }

    /** On a worker. */
    private void awaitRelease() {
        this.heldWorkers.incrementAndGet();
        try {
            check(this.released.await(MAX_HOLD_SECONDS, TimeUnit.SECONDS), "the held generation was not released");
        } catch (InterruptedException e) {
            throw new AssertionError("the held generation was interrupted", e);
        }
    }
}
