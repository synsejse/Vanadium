package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.VanadiumMod;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.generation.GenerationTurns.Step;
import com.synsenetwork.vanadium.live.ClientView;
import com.synsenetwork.vanadium.live.Observation;
import com.synsenetwork.vanadium.live.TestClient;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.runtime.CpuBudget;
import com.synsenetwork.vanadium.travel.EndProgress;
import com.synsenetwork.vanadium.travel.PortalTravel;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.Ticket;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.TicketStorage;
import net.minecraft.world.level.block.Blocks;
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
 * An End portal to chunks that nobody has seen. While the generation is held, a player and a pig stand still in it,
 * whatever the client says, nothing hurts them, and the server goes on. The pig's removal, the portal's, a failure to
 * load and a disconnect each end the journey, without a trace in the End. Both can use a portal that is built again.
 * Then the generation goes on, and both arrive once. The player returns after the credits, and a second time without
 * them, as the pig does.
 *
 * <p>Nobody may have been near the platform in the End before.
 */
final class EndPortalChecks {
    private static final String NAME = "Endfarer";

    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    /** On the ground of the Overworld. Far from the other checks. */
    private static final int PORTAL_X = -8200;
    private static final int PORTAL_Z = -8200;

    /** Beside the portal, in blocks from it. */
    private static final int BESIDE = 4;

    /** On the corner of the platform. The next player who enters the End has it removed by vanilla. */
    private static final BlockPos EXIT = ServerLevel.END_SPAWN_POINT.offset(2, -1, 2);

    /** In blocks, for a client that walks away. */
    private static final double STEP = 0.5;
    private static final float DAMAGE = 100;

    /** In chunks. All tickets of a journey to the End are within. */
    private static final int TICKET_RADIUS = 1;

    /**
     * More than the steps take that run meanwhile. After it the held jobs fail, which {@link #scheduleArrival}
     * reports.
     */
    private static final long MAX_HOLD_SECONDS = 300;
    private static final Duration LIMIT = Duration.ofSeconds(60);

    /** Before {@link VanadiumMod#STOP_TURNS}, which waits for the held turns. */
    private static final Identifier RELEASE =
            Identifier.fromNamespaceAndPath("vanadium_end_portal_checks", "release");

    private final MinecraftServer server;
    private final ServerLevel overworld;
    private final ServerLevel end;
    private final BlockPos portal;
    private final Vec3 inPortal;

    private final int backgroundWorkers = CpuBudget.detect().backgroundWorkers();
    private final AtomicInteger heldWorkers = new AtomicInteger();
    private final CountDownLatch released = new CountDownLatch(1);

    /** The jobs that hold the workers. A failure of theirs is only in here. */
    private final List<CompletableFuture<Void>> held = new ArrayList<>();

    private @Nullable TestClient client;
    private @Nullable Mob pig;

    /** From before the current part. */
    private EndProgress before = new EndProgress(0, 0, 0, 0);
    private @Nullable ServerPlayer old;
    private long mark;

    EndPortalChecks(MinecraftServer server) {
        this.server = server;
        this.overworld = server.overworld();
        this.end = Objects.requireNonNull(server.getLevel(Level.END), "the server has no End");
        this.portal = new BlockPos(PORTAL_X, this.overworld.getMinY() + GROUND_LAYERS, PORTAL_Z);
        this.inPortal = Vec3.atBottomCenterOf(this.portal);

        ServerLifecycleEvents.SERVER_STOPPING.addPhaseOrdering(RELEASE, VanadiumMod.STOP_TURNS);
        ServerLifecycleEvents.SERVER_STOPPING.register(RELEASE, _ -> this.released.countDown());
        ServerLifecycleEvents.SERVER_STOPPED.register(_ -> {
            if (this.client != null) {
                this.client.close();
            }
        });
    }

    void schedule(TickedChecks checks) {
        checks.then("End portals: connect a player", this::connect);
        checks.await("End portals: the player is in the game", LIMIT, this::isReady);
        checks.then("End portals: bring the player to the place of the portal", () -> {
            // Nobody is kicked for floating in creative mode.
            this.player().setGameMode(GameType.CREATIVE);
            this.place(this.player(), this.overworld, this.portal.east(BESIDE));
        });
        checks.await("End portals: the terrain is there", LIMIT, () ->
                this.isReady() && this.overworld.isPositionEntityTicking(this.portal)
                        && ServerIntegrationChecks.isLoginAreaLoaded(this.overworld, this.portal));
        checks.then("End portals: hold the generation", () -> {
            check(this.isUnseen(), "somebody has been on the other side");
            this.buildPortal();
            this.holdGeneration();
        });
        checks.await("End portals: no worker is left for it", LIMIT, () ->
                this.heldWorkers.get() == this.backgroundWorkers);

        this.scheduleHold(checks);
        this.scheduleEdit(checks);
        this.scheduleFailure(checks);
        this.scheduleDisconnect(checks);
        this.scheduleArrival(checks);
        this.scheduleCredits(checks);
        this.scheduleReturn(checks);
        checks.then("End portals: clean up", () -> {
            Objects.requireNonNull(this.client).close();
            this.overworld.setBlockAndUpdate(this.portal, Blocks.AIR.defaultBlockState());
        });
    }

    /** Both stay where they are, and only they wait. */
    private void scheduleHold(TickedChecks checks) {
        checks.then("held End portal: a player and a pig enter", () -> {
            this.before = this.progress(this.overworld);
            this.enterPig();
            this.place(this.player(), this.overworld, this.portal);
        });
        checks.await("held End portal: both wait for the chunks", LIMIT, this::areBothWaiting);
        checks.then("held End portal: the client walks away, and something hurts the pig", () -> {
            Mob waiting = this.pig();
            check(!waiting.hurtServer(this.overworld, waiting.damageSources().lava(), DAMAGE), "the pig was hurt");
            this.mark = this.client().view().mark();
            this.client().move(this.inPortal.add(STEP, 0, 0), 0, 0, true);
        });
        checks.await("held End portal: the client is corrected while the server goes on", LIMIT, () -> {
            this.checkPlayerWaits();
            return this.isReady()
                    && !this.client().view().since(this.mark, Observation.PlayerPlaced.class).isEmpty();
        });
        checks.then("held End portal: remove the pig", () -> {
            Mob waiting = this.pig();
            check(waiting.isAlive() && waiting.position().equals(this.inPortal), () ->
                    "the pig is at " + waiting.position());
            waiting.discard();
        });
        checks.await("held End portal: its journey ends, and the player's goes on", LIMIT, () -> {
            this.checkPlayerWaits();
            EndProgress now = this.progress(this.overworld);
            return now.waiting() == 1 && now.dropped() == this.before.dropped() + 1;
        });
    }

    /** Without the portal both are free again, and wait in the next one as if they had never been in this. */
    private void scheduleEdit(TickedChecks checks) {
        checks.then("removed End portal: another pig enters", () -> {
            this.before = this.progress(this.overworld);
            this.enterPig();
        });
        checks.await("removed End portal: both wait", LIMIT, this::areBothWaiting);
        checks.then("removed End portal: remove it", () -> {
            this.checkPlayerWaits();
            this.overworld.setBlockAndUpdate(this.portal, Blocks.AIR.defaultBlockState());
        });
        checks.await("removed End portal: both journeys end, and start no cooldown", LIMIT, () -> {
            // At the end of each tick. A player's cooldown would be over soon without a portal around them.
            this.checkNoCooldown(this.player());
            this.checkNoCooldown(this.pig());
            EndProgress now = this.progress(this.overworld);
            return now.waiting() == 0 && now.dropped() == this.before.dropped() + 2;
        });
        this.awaitNoJourney(checks, "removed End portal");
        checks.then("removed End portal: the player walks", () ->
                this.client().move(this.inPortal.add(STEP, 0, 0), 0, 0, true));
        checks.await("removed End portal: and gets there", LIMIT, () ->
                this.player().position().equals(this.inPortal.add(STEP, 0, 0)));
        checks.then("removed End portal: build it again", () -> {
            this.buildPortal();
            this.place(this.player(), this.overworld, this.portal);
        });
        checks.await("removed End portal: both wait again", LIMIT, this::areBothWaiting);
        checks.then("removed End portal: remove the pig", () -> this.pig().discard());
        checks.await("removed End portal: only the player still waits", LIMIT, () -> {
            this.checkPlayerWaits();
            return this.progress(this.overworld).waiting() == 1;
        });
    }

    /** Nobody else notices, and the player isn't left in the portal without a way out. */
    private void scheduleFailure(TickedChecks checks) {
        ChunkPos chunk = ChunkPos.containing(ServerLevel.END_SPAWN_POINT);
        checks.await("failed End portal: the chunks are asked for", LIMIT, () ->
                this.end.getChunkSource().chunkMap.getUpdatingChunkIfPresent(chunk.pack()) != null);
        // A tick later, in which the journey has asked for the futures of the chunks.
        checks.then("failed End portal: vanilla gives up on the chunks", () -> {
            this.checkPlayerWaits();
            this.before = this.progress(this.overworld);
            this.end.getDataStorage().computeIfAbsent(TicketStorage.TYPE).removeTicketIf((ticket, pos) ->
                    isOwn(ticket) && ChunkPos.unpack(pos).getChessboardDistance(chunk) <= TICKET_RADIUS, null);
        });
        checks.await("failed End portal: the player is disconnected", LIMIT, () ->
                this.client().view().status() == ClientView.Status.CLOSED && this.isPlayerGone());
        checks.then("failed End portal: and hears why", () -> {
            IOException reason = this.client().view().failure();
            check(reason != null && reason.getMessage().contains("other side of the End portal"), () ->
                    "the client was disconnected for another reason: " + reason);
            check(this.progress(this.overworld).failed() == this.before.failed() + 1, "not failed once");
            this.client().close();
        });
        this.awaitNoJourney(checks, "failed End portal");
        this.scheduleNewLogin(checks, "failed End portal");
    }

    private void scheduleDisconnect(TickedChecks checks) {
        checks.then("disconnect in an End portal: leave the server", () -> {
            this.checkPlayerWaits();
            this.client().close();
        });
        checks.await("disconnect in an End portal: the player is gone", LIMIT, this::isPlayerGone);
        this.awaitNoJourney(checks, "disconnect in an End portal");
        this.scheduleNewLogin(checks, "disconnect in an End portal");
    }

    /** The player was saved in the portal, and nowhere else. */
    private void scheduleNewLogin(TickedChecks checks, String part) {
        checks.then(part + ": come back", this::connect);
        checks.await(part + ": the player waits in the portal", LIMIT, () ->
                this.server.getPlayerList().getPlayerByName(NAME) != null && this.isPlayerWaiting());
    }

    private void awaitNoJourney(TickedChecks checks, String part) {
        checks.await(part + ": nothing is left of the journey", LIMIT, () -> {
            check(this.released.getCount() > 0, "the generation has gone on");
            return this.progress(this.overworld).waiting() == 0 && !this.hasJourneyTickets();
        });
    }

    private void scheduleArrival(TickedChecks checks) {
        checks.then("arrival in the End: a pig enters as well", () -> {
            this.before = this.progress(this.overworld);
            this.enterPig();
        });
        checks.await("arrival in the End: both wait", LIMIT, () -> this.progress(this.overworld).waiting() == 2);
        checks.then("arrival in the End: let the generation go on", () -> {
            this.checkPlayerWaits();
            this.released.countDown();
        });
        checks.await("arrival in the End: the held jobs end", LIMIT, () ->
                this.held.stream().allMatch(CompletableFuture::isDone));
        checks.then("arrival in the End: without a failure", () -> this.held.forEach(CompletableFuture::join));
        checks.await("arrival in the End: both arrive", LIMIT, () -> this.end.getEntity(this.pig().getUUID()) != null
                && this.player().level() == this.end && this.isReady());
        checks.then("arrival in the End: once, on the platform", () -> {
            EndProgress now = this.progress(this.overworld);
            check(now.departed() == this.before.departed() + 2 && now.waiting() == 0, () ->
                    "not each has left once: " + now);
            check(this.overworld.getEntity(this.pig().getUUID()) == null, "the pig is in two levels");
            check(!this.overworld.players().contains(this.player()), "the player is in two levels");
            check(this.end.getBlockState(ServerLevel.END_SPAWN_POINT.below(2)).is(Blocks.OBSIDIAN),
                    "there is no platform");
            Vec3 expected = Vec3.atBottomCenterOf(ServerLevel.END_SPAWN_POINT.below());
            check(this.player().position().equals(expected), () -> "the player is at " + this.player().position());
        });
        checks.await("arrival in the End: no tickets are left", LIMIT, () -> !this.hasJourneyTickets());
    }

    /** They belong to vanilla, and the respawn after them to the connection. */
    private void scheduleCredits(TickedChecks checks) {
        checks.then("credits in the End: the player enters the way back", () -> {
            this.before = this.progress(this.end);
            this.old = this.player();
            check(!this.old.seenCredits, "the player has seen the credits before");
            this.old.setRespawnPosition(new ServerPlayer.RespawnConfig(LevelData.RespawnData.of(Level.OVERWORLD,
                    this.portal.east(BESIDE), 0, 0), true), false);
            this.enterExit(this.old);
        });
        checks.await("credits in the End: they begin", LIMIT, () -> Objects.requireNonNull(this.old).wonGame);
        checks.then("credits in the End: end them", () -> this.client().respawn());
        checks.await("credits in the End: the player is back", LIMIT, () ->
                this.player() != this.old && this.isReady());
        checks.then("credits in the End: at their respawn point, without a journey", () -> {
            ServerPlayer player = this.player();
            check(player.level() == this.overworld && player.seenCredits && !player.wonGame,
                    "the player isn't back in the Overworld after the credits");
            check(player.blockPosition().equals(this.portal.east(BESIDE)), () ->
                    "the player is at " + player.position());
            check(this.progress(this.end).equals(this.before), "a journey has begun for the credits");
        });
    }

    /** Who has seen the credits returns as they are. Without a respawn point a place has to be looked for. */
    private void scheduleReturn(TickedChecks checks) {
        checks.then("return from the End: enter it again", () -> {
            this.old = this.player();
            this.old.setRespawnPosition(null, false);
            this.old.setPortalCooldown(0);
            this.place(this.old, this.overworld, this.portal);
        });
        checks.await("return from the End: the player and the pig are there", LIMIT, () ->
                this.player().level() == this.end && this.isReady()
                        && this.end.getEntity(this.pig().getUUID()) != null);
        checks.then("return from the End: the pig enters the way back", () -> {
            this.before = this.progress(this.end);
            this.enterExit(Objects.requireNonNull(this.end.getEntity(this.pig().getUUID()), "the pig is gone"));
        });
        checks.await("return from the End: the pig arrives", LIMIT, () ->
                this.overworld.getEntity(this.pig().getUUID()) != null);
        checks.then("return from the End: at the world's spawn", () -> {
            Entity arrived = Objects.requireNonNull(this.overworld.getEntity(this.pig().getUUID()), "the pig is gone");
            BlockPos spawn = this.server.getRespawnData().pos();
            check(arrived.getBlockX() == spawn.getX() && arrived.getBlockZ() == spawn.getZ(), () ->
                    "the pig is at " + arrived.position() + ", and not at " + spawn);
            check(this.end.getEntity(arrived.getUUID()) == null, "the pig is in two levels");
            arrived.discard();
            this.enterExit(this.player());
        });
        checks.await("return from the End: the player arrives", LIMIT, () ->
                this.player().level() == this.overworld && this.isReady());
        checks.then("return from the End: once, around the world's spawn", () -> {
            EndProgress now = this.progress(this.end);
            check(now.departed() == this.before.departed() + 2 && now.waiting() == 0, () ->
                    "not each has left once: " + now);
            check(this.player() == this.old, "the player has got a new body");
            check(!this.end.players().contains(this.player()), "the player is in two levels");
            BlockPos spawn = this.server.getRespawnData().pos();
            int radius = this.overworld.getGameRules().get(GameRules.RESPAWN_RADIUS);
            BlockPos at = this.player().blockPosition();
            check(Math.abs(at.getX() - spawn.getX()) <= radius && Math.abs(at.getZ() - spawn.getZ()) <= radius, () ->
                    "the player is at " + at + ", and not around " + spawn);
        });
    }

    private void connect() {
        this.client = TestClient.connect(NAME, this.server.getPort(), this.server.registryAccess());
    }

    private TestClient client() {
        return Objects.requireNonNull(this.client, "nobody has connected");
    }

    private ServerPlayer player() {
        return Objects.requireNonNull(this.server.getPlayerList().getPlayerByName(NAME), NAME);
    }

    private boolean isPlayerGone() {
        return this.server.getPlayerList().getPlayerByName(NAME) == null;
    }

    /** The one that has entered last. After a journey another entity has its UUID. */
    private Mob pig() {
        return Objects.requireNonNull(this.pig, "no pig has entered");
    }

    /** Whether the client has its place and chunks where the server has the player. */
    private boolean isReady() {
        ClientView view = this.client().view();
        view.checkConnected();
        ServerPlayer player = this.server.getPlayerList().getPlayerByName(NAME);
        return player != null && view.status() == ClientView.Status.READY && player.connection.hasClientLoaded()
                && view.placement().position().equals(player.position());
    }

    private void place(Entity entity, ServerLevel level, BlockPos block) {
        Vec3 to = Vec3.atBottomCenterOf(block);
        check(entity.teleportTo(level, to.x, to.y, to.z, Set.of(), 0, 0, false), "somebody was not placed");
    }

    private void buildPortal() {
        check(this.overworld.setBlockAndUpdate(this.portal, Blocks.END_PORTAL.defaultBlockState()),
                "the portal was not built");
    }

    /** It doesn't walk, and ticks as any other. */
    private void enterPig() {
        Mob created = Objects.requireNonNull(EntityTypes.PIG.create(this.overworld, EntitySpawnReason.COMMAND));
        created.setNoAi(true);
        created.setPersistenceRequired();
        created.snapTo(this.inPortal.x, this.inPortal.y, this.inPortal.z, 0, 0);
        check(this.overworld.addFreshEntity(created), "the pig was not added");
        this.pig = created;
    }

    private void enterExit(Entity traveller) {
        this.end.setBlockAndUpdate(EXIT, Blocks.END_PORTAL.defaultBlockState());
        traveller.setPortalCooldown(0);
        this.place(traveller, this.end, EXIT);
    }

    private PortalTravel travel(ServerLevel level) {
        return Objects.requireNonNull(PortalTravel.of(level), "no journeys leave the level");
    }

    private EndProgress progress(ServerLevel level) {
        return this.travel(level).endProgress();
    }

    private boolean isPlayerWaiting() {
        return this.travel(this.overworld).isHeldInEndPortal(this.player()) && this.hasJourneyTickets();
    }

    private boolean areBothWaiting() {
        return this.isPlayerWaiting() && this.travel(this.overworld).isHeldInEndPortal(this.pig());
    }

    private void checkNoCooldown(Entity traveller) {
        check(!traveller.isOnPortalCooldown(), () -> traveller.getPlainTextName() + " has a portal cooldown of "
                + traveller.getPortalCooldown() + " ticks and has gone nowhere");
    }

    private void checkPlayerWaits() {
        check(this.released.getCount() > 0, "the generation has gone on");
        check(this.isPlayerWaiting(), "the player doesn't wait in the portal");
        check(this.player().level() == this.overworld && this.player().position().equals(this.inPortal), () ->
                "the player has moved to " + this.player().position());
        ChunkPos chunk = ChunkPos.containing(ServerLevel.END_SPAWN_POINT);
        check(this.end.getChunkSource().getChunkNow(chunk.x(), chunk.z()) == null,
                "the chunk is there while all background workers are held");
    }

    private boolean isUnseen() {
        return ChunkPos.rangeClosed(ChunkPos.containing(ServerLevel.END_SPAWN_POINT), TICKET_RADIUS).allMatch(pos ->
                this.end.getChunkSource().chunkMap.getUpdatingChunkIfPresent(pos.pack()) == null);
    }

    /** Vanilla's types of tickets are registered, and those of journeys aren't. */
    private static boolean isOwn(Ticket ticket) {
        return BuiltInRegistries.TICKET_TYPE.getKey(ticket.getType()) == null;
    }

    private boolean hasJourneyTickets() {
        TicketStorage storage = this.end.getDataStorage().computeIfAbsent(TicketStorage.TYPE);
        return ChunkPos.rangeClosed(ChunkPos.containing(ServerLevel.END_SPAWN_POINT), TICKET_RADIUS)
                .flatMap(pos -> storage.getTickets(pos.pack()).stream()).anyMatch(EndPortalChecks::isOwn);
    }

    /** Takes all background workers, so that no terrain of the End is generated until the release. */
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
