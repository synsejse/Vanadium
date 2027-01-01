package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.VanadiumMod;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.demand.DemandGate;
import com.synsenetwork.vanadium.demand.DemandProgress;
import com.synsenetwork.vanadium.demand.PlayerDemand;
import com.synsenetwork.vanadium.demand.PlayerDemandAccess;
import com.synsenetwork.vanadium.live.ClientView;
import com.synsenetwork.vanadium.live.TestClient;
import com.synsenetwork.vanadium.live.TickedChecks;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.Ticket;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Two players of their own, far from everybody else. While the plan for the chunks around the first one's new place is
 * held on a worker, the second one travels: its new chunks load and its old ones go. The first one keeps its old
 * chunks meanwhile, and gets those of the place where it is at the release, never those of the held plan. Other
 * tickets in the chunks that it leaves stay. Then the distances change, and both leave the server.
 */
final class DemandChecks {
    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    /** Farther from each other, and from the other checks, than anybody's tickets reach. */
    private static final ChunkPos SETTLER_HOME = new ChunkPos(-60, -40);
    private static final ChunkPos SETTLER_HELD = new ChunkPos(-60, -80);
    private static final ChunkPos SETTLER_LAST = new ChunkPos(-100, -40);
    private static final ChunkPos SCOUT_HOME = new ChunkPos(-60, 40);
    private static final ChunkPos SCOUT_AWAY = new ChunkPos(-60, 80);

    /** Loads, and nothing else. It stands for the tickets of portals, pearls and mods, without their timeouts. */
    private static final TicketType OTHER_TICKET = new TicketType(TicketType.NO_TIMEOUT, TicketType.FLAG_LOADING);

    /** More than the steps take that run meanwhile. After it the turn fails, and with it the server. */
    private static final long MAX_HOLD_SECONDS = 150;
    private static final Duration LIMIT = Duration.ofSeconds(60);

    /** Before {@link VanadiumMod#STOP_TURNS}, which waits for the held turn. */
    private static final Identifier RELEASE = Identifier.fromNamespaceAndPath("vanadium_demand_checks", "release");

    /** Holds every plan for one centre, and lets all others pass. */
    private static final class HeldPlan implements DemandGate {
        private final ChunkPos centre;
        private final AtomicReference<@Nullable Thread> worker = new AtomicReference<>();
        private final CountDownLatch released = new CountDownLatch(1);

        private HeldPlan(ChunkPos centre) {
            this.centre = centre;
        }

        @Override
        public void planned(int chunkX, int chunkZ) {
            if (chunkX != this.centre.x() || chunkZ != this.centre.z()) {
                return;
            }
            this.worker.set(Thread.currentThread());
            try {
                check(this.released.await(MAX_HOLD_SECONDS, TimeUnit.SECONDS), "the held plan was not released");
            } catch (InterruptedException e) {
                throw new AssertionError("the held plan was interrupted", e);
            }
        }
    }

    private final MinecraftServer server;
    private final ServerLevel level;
    private final HeldPlan hold = new HeldPlan(SETTLER_HELD);
    private final List<TestClient> clients = new ArrayList<>();

    /** In chunks, as the server was configured. */
    private final int viewDistance;
    private final int simulationDistance;

    /** Chunks that the settler leaves, and that other tickets keep. */
    private final ChunkPos forced = new ChunkPos(SETTLER_HOME.x() - 1, SETTLER_HOME.z() + 1);
    private final ChunkPos other = new ChunkPos(SETTLER_HOME.x() + 2, SETTLER_HOME.z());

    /** From before the current part. */
    private DemandProgress before = new DemandProgress(0, 0, 0, 0, 0, 0);

    DemandChecks(MinecraftServer server) {
        this.server = server;
        this.level = server.overworld();
        this.viewDistance = server.getPlayerList().getViewDistance();
        this.simulationDistance = server.getPlayerList().getSimulationDistance();

        ServerLifecycleEvents.SERVER_STOPPING.addPhaseOrdering(RELEASE, VanadiumMod.STOP_TURNS);
        ServerLifecycleEvents.SERVER_STOPPING.register(RELEASE, _ -> this.hold.released.countDown());
        ServerLifecycleEvents.SERVER_STOPPED.register(_ -> this.clients.forEach(TestClient::close));
    }

    void schedule(TickedChecks checks) {
        checks.then("demand: connect a settler and a scout", () -> {
            // Only for sources that begin from now on, which those of the two are.
            this.demand().setGate(this.hold);
            this.before = this.demand().progress();
            this.connect("Settler");
            this.connect("Scout");
        });
        checks.await("demand: both are in the game", LIMIT, () -> this.clients.stream().allMatch(client -> {
            client.view().checkConnected();
            return client.view().status() == ClientView.Status.READY;
        }));
        checks.then("demand: take them to their homes", () -> {
            for (String name : List.of("Settler", "Scout")) {
                // Nobody is kicked for floating where the ground hasn't loaded yet.
                this.player(name).setGameMode(GameType.CREATIVE);
            }
            this.travel("Settler", SETTLER_HOME);
            this.travel("Scout", SCOUT_HOME);
        });
        this.awaitLoaded(checks, "demand: the chunks around the settler load", SETTLER_HOME);
        this.awaitLoaded(checks, "demand: the chunks around the scout load", SCOUT_HOME);

        this.scheduleHold(checks);
        this.scheduleObsoletePlan(checks);
        this.scheduleDistances(checks);
        this.scheduleLeaving(checks);
    }

    /** The turn of one player holds up neither another player nor the chunks that it is about to leave. */
    private void scheduleHold(TickedChecks checks) {
        checks.then("held plan: the settler travels", () -> {
            this.level.getChunkSource().updateChunkForced(this.forced, true);
            this.level.getChunkSource().addTicketWithRadius(OTHER_TICKET, this.other, 0);
            this.travel("Settler", SETTLER_HELD);
        });
        checks.await("held plan: it is held", LIMIT, () -> this.hold.worker.get() != null);
        checks.then("held plan: the scout travels", () -> {
            this.checkHeld();
            this.travel("Scout", SCOUT_AWAY);
        });
        checks.await("held plan: the scout's chunks load and its old ones go", LIMIT, () -> {
            this.checkHeld();
            return this.isLoaded(SCOUT_AWAY) && this.hasNoTickets(SCOUT_HOME) && this.isUnloaded(SCOUT_HOME);
        });
    }

    private void scheduleObsoletePlan(TickedChecks checks) {
        checks.then("obsolete plan: the settler travels on before its release", () -> {
            this.checkHeld();
            this.travel("Settler", SETTLER_LAST);
            this.hold.released.countDown();
        });
        checks.await("obsolete plan: only the last place's chunks load", LIMIT, () -> {
            check(this.hasNoTickets(SETTLER_HELD), "a chunk of the obsolete plan got a ticket");
            return this.isLoaded(SETTLER_LAST) && this.hasNoTickets(SETTLER_HOME);
        });
        checks.then("obsolete plan: it was refused, and other tickets are left alone", () -> {
            DemandProgress now = this.demand().progress();
            check(now.refused() > this.before.refused(), "the obsolete plan was not refused");
            check(now.plannedByTurns() > this.before.plannedByTurns(), "no turn has planned anything");
            check(now.plannedByHost() == this.before.plannedByHost(), "the server thread has planned");

            check(this.hasTicket(this.forced, TicketType.FORCED), "the forced chunk has lost its ticket");
            check(this.hasTicket(this.other, OTHER_TICKET), "a ticket that isn't the players' is gone");
            check(this.isFull(this.forced) && this.isFull(this.other), "a chunk with another ticket was unloaded");
            this.level.getChunkSource().updateChunkForced(this.forced, false);
            this.level.getChunkSource().removeTicketWithRadius(OTHER_TICKET, this.other, 0);
        });
        checks.await("obsolete plan: the settler's old chunks go", LIMIT, () -> this.isUnloaded(SETTLER_HOME));
    }

    private void scheduleDistances(TickedChecks checks) {
        checks.then("distances: one chunk more", () -> {
            this.server.getPlayerList().setViewDistance(this.viewDistance + 1);
            int ticketLevel = this.simulationLevel();
            this.server.getPlayerList().setSimulationDistance(this.simulationDistance + 1);
            check(this.simulationLevel() == ticketLevel - 1, "the simulation distance did not change");
        });
        checks.await("distances: the ring around the old chunks loads", LIMIT, () ->
                this.all(SETTLER_LAST, this.viewDistance + 1, this::isFullWithTicket)
                        && this.all(SCOUT_AWAY, this.viewDistance + 1, this::isFullWithTicket));
        checks.then("distances: as before", () -> {
            this.server.getPlayerList().setViewDistance(this.viewDistance);
            this.server.getPlayerList().setSimulationDistance(this.simulationDistance);
        });
        checks.await("distances: just the ring has lost its tickets", LIMIT, () -> {
            check(this.isLoaded(SETTLER_LAST) && this.isLoaded(SCOUT_AWAY), "a chunk within the distance has gone");
            return this.all(SETTLER_LAST, this.viewDistance + 1, pos ->
                    SETTLER_LAST.getChessboardDistance(pos) <= this.viewDistance
                            || !this.hasTicket(pos, TicketType.PLAYER_LOADING));
        });
    }

    private void scheduleLeaving(TickedChecks checks) {
        checks.then("leaving: close both connections", () -> {
            this.clients.forEach(TestClient::close);
            this.demand().setGate(DemandGate.OPEN);
        });
        checks.await("leaving: nothing is loaded for them any more", LIMIT, () ->
                this.hasNoTickets(SETTLER_LAST) && this.isUnloaded(SETTLER_LAST)
                        && this.hasNoTickets(SCOUT_AWAY) && this.isUnloaded(SCOUT_AWAY));
    }

    private void connect(String name) {
        this.clients.add(TestClient.connect(name, this.server.getPort(), this.server.registryAccess()));
    }

    private ServerPlayer player(String name) {
        return Objects.requireNonNull(this.server.getPlayerList().getPlayerByName(name), name);
    }

    /** The level hears of it at once, and not only when the client has accepted its new place. */
    private void travel(String name, ChunkPos to) {
        ServerPlayer player = this.player(name);
        BlockPos spot = to.getBlockAt(8, this.level.getMinY() + GROUND_LAYERS, 8);
        check(player.teleportTo(this.level, spot.getX() + 0.5, spot.getY(), spot.getZ() + 0.5, Set.of(), 0, 0, false),
                name + " was not placed");
        this.level.getChunkSource().move(player);
        check(player.getLastSectionPos().chunk().equals(to), name + " is not in its new chunk");
    }

    private void awaitLoaded(TickedChecks checks, String label, ChunkPos centre) {
        checks.await(label, LIMIT, () -> this.isLoaded(centre));
    }

    /** A turn has the plan, and nobody else has anything of it. The chunks from before it are still wanted. */
    private void checkHeld() {
        VanadiumServer vanadium = Objects.requireNonNull(VanadiumServer.instance(), "Vanadium has no server");
        check(vanadium.turns().runningTurns().stream().anyMatch(turn -> turn.thread() == this.hold.worker.get()),
                "the plan is held by no turn");
        check(this.hasNoTickets(SETTLER_HELD), "a chunk got its ticket before its plan was there");
        check(this.isLoaded(SETTLER_HOME), "the settler's old chunks went before the new ones were counted");
    }

    private boolean isLoaded(ChunkPos centre) {
        return this.all(centre, this.viewDistance, this::isFullWithTicket);
    }

    private boolean hasNoTickets(ChunkPos centre) {
        return this.all(centre, this.viewDistance, pos -> !this.hasTicket(pos, TicketType.PLAYER_LOADING));
    }

    private boolean isUnloaded(ChunkPos centre) {
        return this.all(centre, this.viewDistance, pos ->
                this.level.getChunkSource().chunkMap.getUpdatingChunkIfPresent(pos.pack()) == null);
    }

    /** Whether it holds for all chunks up to this distance. */
    private boolean all(ChunkPos centre, int distance, Predicate<ChunkPos> condition) {
        return ChunkPos.rangeClosed(centre, distance).allMatch(condition);
    }

    private boolean isFullWithTicket(ChunkPos pos) {
        return this.hasTicket(pos, TicketType.PLAYER_LOADING) && this.isFull(pos);
    }

    private boolean isFull(ChunkPos pos) {
        return this.level.getChunkSource().getChunkNow(pos.x(), pos.z()) != null;
    }

    private boolean hasTicket(ChunkPos pos, TicketType type) {
        return this.tickets(pos).stream().anyMatch(ticket -> ticket.getType() == type);
    }

    /** Of the settler's ticket, which vanilla keeps. */
    private int simulationLevel() {
        return this.tickets(SETTLER_LAST).stream()
                .filter(ticket -> ticket.getType() == TicketType.PLAYER_SIMULATION)
                .findAny().orElseThrow(() -> new AssertionError("the settler's chunk has no ticket for simulation"))
                .getTicketLevel();
    }

    private List<Ticket> tickets(ChunkPos pos) {
        return ((PlayerDemandAccess) this.level.getChunkSource().chunkMap.getDistanceManager())
                .vanadium$ticketStorage().getTickets(pos.pack());
    }

    private PlayerDemand demand() {
        return Objects.requireNonNull(PlayerDemand.of(this.level), "no turns plan the level's chunks");
    }
}
