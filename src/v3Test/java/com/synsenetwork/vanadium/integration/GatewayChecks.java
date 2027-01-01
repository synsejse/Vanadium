package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.VanadiumMod;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.generation.GenerationTurns.Step;
import com.synsenetwork.vanadium.live.ClientView;
import com.synsenetwork.vanadium.live.Observation;
import com.synsenetwork.vanadium.live.TestClient;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.mixin.world.level.block.entity.TheEndGatewayAccessor;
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
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.TicketStorage;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.TheEndGatewayBlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * An End gateway that nobody has used, while no terrain is generated where its exit belongs. A player, and a pig with a
 * chicken on it, wait in it. Meanwhile another gateway takes a pig to loaded chunks and the server goes on. The
 * gateway's removal and a failure to load each end the journeys, without an exit, and the client stays connected. Then
 * the generation goes on, both arrive at the one exit that is built, and the player returns through it.
 */
final class GatewayChecks {
    private static final String NAME = "Wayfarer";

    /** In the End, as far from the middle as vanilla's. The exit is at negative coordinates, too. */
    private static final BlockPos GATEWAY = new BlockPos(-64, 80, -72);

    /** Leads to {@link #NEAR_EXIT}. In the chunk of the other one, as all of the scene is. */
    private static final BlockPos NEAR_GATEWAY = GATEWAY.offset(2, 0, 6);
    private static final BlockPos NEAR_EXIT = GATEWAY.offset(8, 0, 5);

    /** Outside both gateways. */
    private static final BlockPos BESIDE = GATEWAY.offset(4, 0, 0);

    /** Of the floor below all of them, in blocks from the gateway. */
    private static final int FLOOR_MIN = -1;
    private static final int FLOOR_MAX = 9;

    /** Where vanilla begins to look for an exit, in blocks from the middle of the End. */
    private static final double EXIT_DISTANCE = 1024;

    /** In chunks from the gateway. All tickets of journeys to a new exit are farther away, and nobody else's. */
    private static final int FAR_CHUNKS = 20;

    /** In blocks. Vanilla arrives within this distance of a gateway, along x and z. */
    private static final int ARRIVAL_DISTANCE = 5;

    /** In chunks around the exit that are searched for a second one. */
    private static final int TWIN_RADIUS = 2;

    /** In blocks, for a client that walks away. */
    private static final double STEP = 0.5;
    private static final float DAMAGE = 100;

    /** More than the steps take that run meanwhile. After it the held jobs fail, which is reported at the arrival. */
    private static final long MAX_HOLD_SECONDS = 300;
    private static final Duration LIMIT = Duration.ofSeconds(60);

    /** The scan asks for one chunk after the other, each with the terrain around it. */
    private static final Duration GENERATION_LIMIT = Duration.ofSeconds(180);

    /** Before {@link VanadiumMod#STOP_TURNS}, which waits for the held turns. */
    private static final Identifier RELEASE = Identifier.fromNamespaceAndPath("vanadium_gateway_checks", "release");

    private final MinecraftServer server;
    private final ServerLevel end;
    private final ChunkPos gatewayChunk = ChunkPos.containing(GATEWAY);

    /** Where the scan begins. */
    private final ChunkPos destination;

    private final int backgroundWorkers = CpuBudget.detect().backgroundWorkers();
    private final AtomicInteger heldWorkers = new AtomicInteger();
    private final CountDownLatch released = new CountDownLatch(1);

    /** The jobs that hold the workers. A failure of theirs is only in here. */
    private final List<CompletableFuture<Void>> held = new ArrayList<>();

    private @Nullable TestClient client;
    private @Nullable ServerPlayer traveller;
    private @Nullable Mob pig;
    private @Nullable Mob chicken;
    private @Nullable Mob nearPig;
    private @Nullable BlockPos exit;

    /** From before the current part. */
    private EndProgress before = new EndProgress(0, 0, 0, 0);
    private long mark;

    GatewayChecks(MinecraftServer server) {
        this.server = server;
        this.end = Objects.requireNonNull(server.getLevel(Level.END), "the server has no End");
        Vec3 first = new Vec3(GATEWAY.getX(), 0, GATEWAY.getZ()).normalize().scale(EXIT_DISTANCE);
        this.destination = ChunkPos.containing(BlockPos.containing(first));

        ServerLifecycleEvents.SERVER_STOPPING.addPhaseOrdering(RELEASE, VanadiumMod.STOP_TURNS);
        ServerLifecycleEvents.SERVER_STOPPING.register(RELEASE, _ -> this.released.countDown());
        ServerLifecycleEvents.SERVER_STOPPED.register(_ -> {
            if (this.client != null) {
                this.client.close();
            }
        });
    }

    void schedule(TickedChecks checks) {
        checks.then("End gateways: connect a player", () ->
                this.client = TestClient.connect(NAME, this.server.getPort(), this.server.registryAccess()));
        checks.await("End gateways: the player is in the game", LIMIT, this::isReady);
        checks.then("End gateways: bring the player to the place of the gateway", () -> {
            this.traveller = this.player();
            // Nobody is kicked for floating in creative mode.
            this.traveller.setGameMode(GameType.CREATIVE);
            this.place(this.traveller, BESIDE);
        });
        checks.await("End gateways: the terrain is there", LIMIT, () ->
                this.isReady() && this.end.isPositionEntityTicking(GATEWAY));
        checks.then("End gateways: hold the generation", () -> {
            check(this.end.getChunkSource().chunkMap.getUpdatingChunkIfPresent(this.destination.pack()) == null,
                    "somebody has been where the exit belongs");
            this.buildScene();
            this.holdGeneration();
        });
        checks.await("End gateways: no worker is left for it", LIMIT, () ->
                this.heldWorkers.get() == this.backgroundWorkers);

        this.scheduleHold(checks);
        this.scheduleUnrelated(checks);
        this.scheduleRemoval(checks);
        this.scheduleFailure(checks);
        this.scheduleArrival(checks);
        this.scheduleReturn(checks);
        checks.then("End gateways: clean up", () -> {
            Objects.requireNonNull(this.client).close();
            this.end.setBlockAndUpdate(GATEWAY, Blocks.AIR.defaultBlockState());
            this.end.setBlockAndUpdate(NEAR_GATEWAY, Blocks.AIR.defaultBlockState());
        });
    }

    /** All stay where they are, and only they wait. */
    private void scheduleHold(TickedChecks checks) {
        checks.then("held End gateway: a player enters", () -> {
            this.before = this.progress();
            this.place(this.player(), GATEWAY);
        });
        checks.await("held End gateway: the player waits", LIMIT, this::isPlayerWaiting);
        checks.then("held End gateway: a pig with a chicken enters as well", () -> {
            this.pig = this.add(EntityTypes.PIG, GATEWAY);
            this.chicken = this.add(EntityTypes.CHICKEN, GATEWAY);
            check(this.chicken.startRiding(this.pig, true, false), "the chicken does not ride");
        });
        checks.await("held End gateway: both wait, after the gateway's own cooldown", LIMIT, this::areBothWaiting);
        checks.then("held End gateway: the client walks away, and something hurts the pig", () -> {
            check(!this.pig().hurtServer(this.end, this.pig().damageSources().lava(), DAMAGE), "the pig was hurt");
            this.mark = this.client().view().mark();
            this.client().move(Vec3.atBottomCenterOf(GATEWAY).add(STEP, 0, 0), 0, 0, true);
        });
        checks.await("held End gateway: the client is corrected", LIMIT, () -> {
            this.checkBothWait();
            return this.isReady() && !this.client().view().since(this.mark, Observation.PlayerPlaced.class).isEmpty();
        });
    }

    /** Who needs nothing from the held generation travels meanwhile. */
    private void scheduleUnrelated(TickedChecks checks) {
        checks.then("other End gateway: a pig enters", () -> this.nearPig = this.add(EntityTypes.PIG, NEAR_GATEWAY));
        checks.await("other End gateway: it arrives while the others wait", LIMIT, () -> {
            this.checkBothWait();
            return Objects.requireNonNull(this.nearPig).blockPosition().equals(NEAR_EXIT);
        });
        checks.then("other End gateway: once", () -> {
            EndProgress now = this.progress();
            check(now.departed() == this.before.departed() + 1, () -> "not one has left: " + now);
            Objects.requireNonNull(this.nearPig).discard();
        });
    }

    /** Nothing is left of the journeys, and everybody is free again. */
    private void scheduleRemoval(TickedChecks checks) {
        checks.then("removed End gateway: remove it", () -> {
            this.checkBothWait();
            this.end.setBlockAndUpdate(GATEWAY, Blocks.AIR.defaultBlockState());
        });
        this.awaitNoJourney(checks, "removed End gateway");
        checks.then("removed End gateway: the player walks", () ->
                this.client().move(Vec3.atBottomCenterOf(GATEWAY).add(STEP, 0, 0), 0, 0, true));
        checks.await("removed End gateway: and gets there", LIMIT, () ->
                this.player().position().equals(Vec3.atBottomCenterOf(GATEWAY).add(STEP, 0, 0)));
        checks.then("removed End gateway: build it again", () -> {
            this.end.setBlockAndUpdate(GATEWAY, Blocks.END_GATEWAY.defaultBlockState());
            this.place(this.player(), GATEWAY);
        });
        checks.await("removed End gateway: both wait again", LIMIT, this::areBothWaiting);
    }

    /** The player is let go and stays connected, and the gateway can be used again later. */
    private void scheduleFailure(TickedChecks checks) {
        checks.await("failed End gateway: the first chunk is asked for", LIMIT, () ->
                this.end.getChunkSource().chunkMap.getUpdatingChunkIfPresent(this.destination.pack()) != null);
        // A tick later, in which the journey has asked for the future of the chunk.
        checks.then("failed End gateway: vanilla gives up on the chunk", () -> {
            this.checkBothWait();
            this.before = this.progress();
            this.end.getDataStorage().computeIfAbsent(TicketStorage.TYPE).removeTicketIf(this::isJourneyTicket, null);
        });
        this.awaitNoJourney(checks, "failed End gateway");
        checks.then("failed End gateway: once for both, who are still there", () -> {
            EndProgress now = this.progress();
            check(now.failed() == this.before.failed() + 1, () -> "not failed once: " + now);
            check(this.isReady(), "the client has lost its place");
        });
        checks.await("failed End gateway: both wait in the next try", LIMIT, this::areBothWaiting);
    }

    private void awaitNoJourney(TickedChecks checks, String part) {
        checks.await(part + ": nothing is left of the journeys", LIMIT, () -> {
            check(this.released.getCount() > 0, "the generation has gone on");
            return this.progress().waiting() == 0 && !this.hasJourneyTickets();
        });
        checks.then(part + ": and nobody has gone", () -> {
            check(!this.travel().isHeld(this.player()) && !this.travel().isHeld(this.pig()), "somebody is still held");
            check(!this.pig().isOnPortalCooldown() && !this.player().isOnPortalCooldown(),
                    "the gateway gave a cooldown to a traveller who stayed");
            check(this.player() == this.traveller && this.isNear(this.player(), GATEWAY)
                    && this.isNear(this.pig(), GATEWAY), "somebody has left");
        });
    }

    private void scheduleArrival(TickedChecks checks) {
        checks.then("arrival at an End gateway: let the generation go on", () -> {
            this.checkBothWait();
            check(this.exitOf(GATEWAY) == null, "there is an exit without its chunks");
            this.before = this.progress();
            this.released.countDown();
        });
        checks.await("arrival at an End gateway: the held jobs end", LIMIT, () ->
                this.held.stream().allMatch(CompletableFuture::isDone));
        checks.then("arrival at an End gateway: without a failure", () -> this.held.forEach(CompletableFuture::join));
        checks.await("arrival at an End gateway: both arrive", GENERATION_LIMIT, () -> {
            this.exit = this.exitOf(GATEWAY);
            return this.exit != null && this.isNear(this.player(), this.exit) && this.isNear(this.pig(), this.exit)
                    && this.isReady();
        });
        checks.await("arrival at an End gateway: the surroundings are there", LIMIT, () ->
                this.aroundExit().stream().allMatch(pos ->
                        this.end.getChunkSource().getChunkNow(pos.x(), pos.z()) != null));
        checks.then("arrival at an End gateway: once, as they were, at one exit", () -> {
            EndProgress now = this.progress();
            check(now.departed() == this.before.departed() + 2 && now.waiting() == 0, () ->
                    "not each has left once: " + now);
            check(this.player() == this.traveller, "the player has got a new body");
            check(this.end.getEntity(this.pig().getUUID()) == this.pig() && this.pig().isAlive(), "the pig is gone");
            check(this.chicken().getVehicle() == this.pig() && this.isNear(this.chicken(), this.exit()),
                    "the chicken has lost the pig");
            check(GATEWAY.equals(this.exitOf(this.exit())), "the exit doesn't lead back");
            check(this.countExits() == 1, () -> "there are " + this.countExits() + " exits");
        });
        checks.await("arrival at an End gateway: no tickets are left", LIMIT, () -> !this.hasJourneyTickets());
        checks.then("arrival at an End gateway: remove the animals", () -> {
            this.chicken().discard();
            this.pig().discard();
        });
    }

    /** The exit is known, but not loaded by anybody near. */
    private void scheduleReturn(TickedChecks checks) {
        checks.then("return through an End gateway: the player enters the exit", () -> {
            this.before = this.progress();
            this.player().setPortalCooldown(0);
            this.place(this.player(), this.exit());
        });
        checks.await("return through an End gateway: the player arrives", GENERATION_LIMIT, () ->
                this.isNear(this.player(), GATEWAY) && this.isReady());
        checks.then("return through an End gateway: once, on the ground", () -> {
            EndProgress now = this.progress();
            check(now.departed() == this.before.departed() + 1 && now.waiting() == 0, () -> "not left once: " + now);
            check(this.player() == this.traveller, "the player has got a new body");
            BlockPos below = this.player().blockPosition().below();
            check(this.end.getBlockState(below).isCollisionShapeFullBlock(this.end, below), () ->
                    "the player is in the air at " + this.player().position());
            check(this.exit().equals(this.exitOf(GATEWAY)), "the gateway has got another exit");
        });
    }

    private TestClient client() {
        return Objects.requireNonNull(this.client, "nobody has connected");
    }

    private ServerPlayer player() {
        return Objects.requireNonNull(this.server.getPlayerList().getPlayerByName(NAME), NAME);
    }

    private Mob pig() {
        return Objects.requireNonNull(this.pig, "no pig has entered");
    }

    private Mob chicken() {
        return Objects.requireNonNull(this.chicken, "no chicken has entered");
    }

    private BlockPos exit() {
        return Objects.requireNonNull(this.exit, "nobody has arrived");
    }

    /** Whether the client has its place and chunks where the server has the player. */
    private boolean isReady() {
        ClientView view = this.client().view();
        view.checkConnected();
        ServerPlayer player = this.server.getPlayerList().getPlayerByName(NAME);
        return player != null && view.status() == ClientView.Status.READY && player.connection.hasClientLoaded()
                && view.placement().position().equals(player.position());
    }

    private void place(Entity entity, BlockPos block) {
        Vec3 to = Vec3.atBottomCenterOf(block);
        check(entity.teleportTo(this.end, to.x, to.y, to.z, Set.of(), 0, 0, false), "somebody was not placed");
    }

    private void buildScene() {
        for (int x = FLOOR_MIN; x <= FLOOR_MAX; x++) {
            for (int z = FLOOR_MIN; z <= FLOOR_MAX; z++) {
                this.end.setBlockAndUpdate(GATEWAY.offset(x, -1, z), Blocks.END_STONE.defaultBlockState());
            }
        }
        this.end.setBlockAndUpdate(GATEWAY, Blocks.END_GATEWAY.defaultBlockState());
        this.end.setBlockAndUpdate(NEAR_GATEWAY, Blocks.END_GATEWAY.defaultBlockState());
        this.gatewayAt(NEAR_GATEWAY).setExitPosition(NEAR_EXIT, true);
    }

    /** It doesn't walk, and ticks as any other. */
    private Mob add(EntityType<? extends Mob> type, BlockPos block) {
        Mob created = Objects.requireNonNull(type.create(this.end, EntitySpawnReason.COMMAND));
        created.setNoAi(true);
        created.setPersistenceRequired();
        Vec3 at = Vec3.atBottomCenterOf(block);
        created.snapTo(at.x, at.y, at.z, 0, 0);
        check(this.end.addFreshEntity(created), "a mob was not added");
        return created;
    }

    private TheEndGatewayBlockEntity gatewayAt(BlockPos pos) {
        LevelChunk chunk = this.end.getChunkSource().getChunkNow(ChunkPos.containing(pos).x(),
                ChunkPos.containing(pos).z());
        check(chunk != null, () -> "the gateway at " + pos + " isn't loaded");
        if (chunk.getBlockEntity(pos) instanceof TheEndGatewayBlockEntity gateway) {
            return gateway;
        }
        throw new AssertionError("there is no gateway at " + pos);
    }

    /** Null if the gateway has none yet, or has gone out of the loaded chunks with all who used it. */
    private @Nullable BlockPos exitOf(BlockPos pos) {
        ChunkPos chunk = ChunkPos.containing(pos);
        if (this.end.getChunkSource().getChunkNow(chunk.x(), chunk.z()) == null) {
            return this.exit;
        }
        return ((TheEndGatewayAccessor) this.gatewayAt(pos)).vanadium$exit();
    }

    /** Those around the exit that lead to the gateway. Vanilla's terrain can have others. */
    private int countExits() {
        int exits = 0;
        for (ChunkPos pos : this.aroundExit()) {
            LevelChunk chunk = this.end.getChunkSource().getChunkNow(pos.x(), pos.z());
            check(chunk != null, () -> "the surroundings of the exit aren't loaded at " + pos);
            for (BlockEntity entity : chunk.getBlockEntities().values()) {
                if (entity instanceof TheEndGatewayBlockEntity
                        && GATEWAY.equals(((TheEndGatewayAccessor) entity).vanadium$exit())) {
                    exits++;
                }
            }
        }
        return exits;
    }

    private List<ChunkPos> aroundExit() {
        return ChunkPos.rangeClosed(ChunkPos.containing(this.exit()), TWIN_RADIUS).toList();
    }

    private boolean isNear(Entity entity, BlockPos gateway) {
        return Mth.abs(entity.getBlockX() - gateway.getX()) <= ARRIVAL_DISTANCE
                && Mth.abs(entity.getBlockZ() - gateway.getZ()) <= ARRIVAL_DISTANCE;
    }

    private PortalTravel travel() {
        return Objects.requireNonNull(PortalTravel.of(this.end), "no journeys leave the End");
    }

    private EndProgress progress() {
        return this.travel().gatewayProgress();
    }

    private boolean isPlayerWaiting() {
        return this.travel().isHeld(this.player()) && this.hasJourneyTickets();
    }

    private boolean areBothWaiting() {
        return this.isPlayerWaiting() && this.travel().isHeld(this.pig());
    }

    private void checkBothWait() {
        check(this.released.getCount() > 0, "the generation has gone on");
        check(this.areBothWaiting(), "not both wait in the gateway");
        Vec3 inGateway = Vec3.atBottomCenterOf(GATEWAY);
        check(this.player().position().equals(inGateway), () -> "the player is at " + this.player().position());
        check(this.pig().position().equals(inGateway), () -> "the pig is at " + this.pig().position());
        check(this.chicken().getVehicle() == this.pig(), "the chicken has got off");
        check(this.end.getChunkSource().getChunkNow(this.destination.x(), this.destination.z()) == null,
                "the chunk is there while all background workers are held");
    }

    /** Vanilla's types of tickets are registered, and those of journeys aren't. */
    private boolean isJourneyTicket(Ticket ticket, long chunk) {
        return BuiltInRegistries.TICKET_TYPE.getKey(ticket.getType()) == null
                && ChunkPos.unpack(chunk).getChessboardDistance(this.gatewayChunk) > FAR_CHUNKS;
    }

    private boolean hasJourneyTickets() {
        AtomicBoolean found = new AtomicBoolean();
        this.end.getDataStorage().computeIfAbsent(TicketStorage.TYPE).removeTicketIf((ticket, chunk) -> {
            if (this.isJourneyTicket(ticket, chunk)) {
                found.set(true);
            }
            // Only looks at them.
            return false;
        }, null);
        return found.get();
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
