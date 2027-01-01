package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.VanadiumMod;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.live.ClientView;
import com.synsenetwork.vanadium.live.TestClient;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.travel.PortalTravel;
import com.synsenetwork.vanadium.travel.TravelGate;
import com.synsenetwork.vanadium.travel.TravelProgress;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.UUIDUtil;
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
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.NetherPortalBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * A portal to a part of the Nether that nobody has seen, at negative coordinates. The search for a place on the other
 * side is held on a worker: first for a pig that is removed meanwhile, and then for a player who disconnects. Nothing
 * may be built for them, and their chunks go. The player comes back and is held again, while another pig goes through
 * and gets a portal built, although the border moves far away. The player takes that one, although the own search is
 * still held, and then goes back.
 */
final class PortalChecks {
    private static final String NAME = "Voyager";

    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    /** The lowest corner of the opening, in blocks from the floor. Far from the other checks. */
    private static final BlockPos PORTAL = new BlockPos(-1024, 1, -1025);

    /** Beside the portal, in blocks from its corner. */
    private static final Vec3 BESIDE = new Vec3(1, 0, 8.5);

    private static final int WIDTH = 2;
    private static final int HEIGHT = 3;

    /** Of the Nether, in blocks of the Overworld. */
    private static final int SCALE = 8;

    /** How far from the exit vanilla builds a portal or takes one, in blocks: in the Nether and the Overworld. */
    private static final int NETHER_REACH = 16;
    private static final int OVERWORLD_REACH = 128;

    /** In chunks. Every ticket of a journey to the Nether has its middle within. */
    private static final int TICKET_RADIUS = 3;

    /** In ticks, for a player in creative mode. Long enough for the preparation to begin before it is over. */
    private static final int PORTAL_DELAY = 20;

    /** Of the Nether's border while the pig travels, in blocks and ticks. It moves in every tick, far from the exit. */
    private static final double BORDER_FROM = 1_000_000;
    private static final double BORDER_TO = 100_000;
    private static final long BORDER_TICKS = 24_000_000;

    /** More than the steps take that run meanwhile. After it the turn fails, and with it the server. */
    private static final long MAX_HOLD_SECONDS = 150;
    private static final Duration LIMIT = Duration.ofSeconds(60);

    /** Before {@link VanadiumMod#STOP_TURNS}, which waits for the held turn. */
    private static final Identifier RELEASE = Identifier.fromNamespaceAndPath("vanadium_portal_checks", "release");

    /** Holds the searches of one traveller, and lets all others pass. */
    private static final class HeldSearch implements TravelGate {
        private final UUID traveller;
        private final AtomicReference<@Nullable Thread> worker = new AtomicReference<>();
        private final CountDownLatch released = new CountDownLatch(1);

        private HeldSearch(UUID traveller) {
            this.traveller = traveller;
        }

        @Override
        public void searched(UUID searching) {
            if (!searching.equals(this.traveller)) {
                return;
            }
            this.worker.set(Thread.currentThread());
            try {
                check(this.released.await(MAX_HOLD_SECONDS, TimeUnit.SECONDS), "the held search was not released");
            } catch (InterruptedException e) {
                throw new AssertionError("the held search was interrupted", e);
            }
        }
    }

    private final MinecraftServer server;
    private final ServerLevel overworld;
    private final ServerLevel nether;
    private final BlockPos portal;
    private final Vec3 inPortal;

    /** In the Nether, for who stands {@link #inPortal}. */
    private final BlockPos exit;
    private final int creativeDelay;

    private final double borderSize;

    private @Nullable HeldSearch hold;
    private @Nullable TestClient client;
    private @Nullable Mob pig;

    /** From before the current part. */
    private TravelProgress before = new TravelProgress(0, 0, 0, 0, 0);

    /** Whether the way back leads to {@link #portal}, by vanilla's distance. */
    private boolean returnsToPortal;

    PortalChecks(MinecraftServer server) {
        this.server = server;
        this.overworld = server.overworld();
        this.nether = Objects.requireNonNull(server.getLevel(Level.NETHER), "the server has no Nether");
        this.portal = PORTAL.above(this.overworld.getMinY() + GROUND_LAYERS);
        this.inPortal = Vec3.atLowerCornerOf(this.portal).add(1, 0, 0.5);
        this.exit = BlockPos.containing(this.inPortal.x / SCALE, this.inPortal.y, this.inPortal.z / SCALE);
        this.borderSize = this.nether.getWorldBorder().getSize();
        this.creativeDelay = this.overworld.getGameRules().get(GameRules.PLAYERS_NETHER_PORTAL_CREATIVE_DELAY);

        ServerLifecycleEvents.SERVER_STOPPING.addPhaseOrdering(RELEASE, VanadiumMod.STOP_TURNS);
        ServerLifecycleEvents.SERVER_STOPPING.register(RELEASE, _ -> this.release());
        ServerLifecycleEvents.SERVER_STOPPED.register(_ -> {
            if (this.client != null) {
                this.client.close();
            }
        });
    }

    void schedule(TickedChecks checks) {
        checks.then("portals: connect a player", this::connect);
        checks.await("portals: the player is in the game", LIMIT, this::isReady);
        checks.then("portals: bring the player to the place of the portal", () -> {
            this.setDelay(PORTAL_DELAY);
            // Creative mode has the delay above, and nobody is kicked for floating.
            this.player().setGameMode(GameType.CREATIVE);
            this.place(Vec3.atLowerCornerOf(this.portal).add(BESIDE));
        });
        checks.await("portals: the terrain is there", LIMIT, () ->
                this.isReady() && this.overworld.isPositionEntityTicking(this.portal));
        checks.then("portals: build it", () -> {
            check(this.isUnloaded(), "somebody has been on the other side");
            this.buildPortal();
        });

        this.scheduleRemoval(checks);
        this.scheduleDisconnect(checks);
        this.scheduleTravel(checks);
        this.scheduleReturn(checks);
        checks.then("portals: clean up", this::cleanUp);
    }

    /** Who is gone gets no portal, and doesn't keep the chunks on the other side. */
    private void scheduleRemoval(TickedChecks checks) {
        checks.then("removed traveller: a pig enters", () -> {
            this.pig = this.pig();
            this.beginPart(this.pig.getUUID());
            this.enter(this.pig);
        });
        checks.await("removed traveller: its search is held", LIMIT, this::isHeld);
        checks.then("removed traveller: it waits in the portal", () -> {
            Mob waiting = Objects.requireNonNull(this.pig);
            check(waiting.isAlive() && waiting.level() == this.overworld, "the pig has left before its portal");
            check(waiting.position().equals(this.inPortal), () -> "the pig has moved to " + waiting.position());
            check(this.hasJourneyTickets(), "the chunks on the other side have no tickets");
            waiting.discard();
        });
        checks.await("removed traveller: its journey ends and its chunks go", LIMIT, () -> {
            this.checkHeld();
            return this.progress().dropped() == this.before.dropped() + 1 && !this.hasJourneyTickets()
                    && this.isUnloaded();
        });
        checks.then("removed traveller: release its search", this::endAbandoned);
    }

    /** The player is saved where they wait, and nowhere else. */
    private void scheduleDisconnect(TickedChecks checks) {
        checks.then("disconnect: the player enters", () -> {
            this.beginPart(UUIDUtil.createOfflinePlayerUUID(NAME));
            this.place(this.inPortal);
        });
        checks.await("disconnect: the search is held and the delay is over", LIMIT, () ->
                this.isHeld() && this.isDelayOver());
        checks.then("disconnect: leave the server", () -> {
            this.checkWaiting();
            Objects.requireNonNull(this.client).close();
        });
        checks.await("disconnect: the journey ends and its chunks go", LIMIT, () -> {
            this.checkHeld();
            return this.server.getPlayerList().getPlayerByName(NAME) == null
                    && this.progress().dropped() == this.before.dropped() + 1 && !this.hasJourneyTickets()
                    && this.isUnloaded();
        });
        checks.then("disconnect: release the search", this::endAbandoned);
    }

    private void scheduleTravel(TickedChecks checks) {
        checks.then("travel: the player comes back", () -> {
            this.beginPart(UUIDUtil.createOfflinePlayerUUID(NAME));
            this.connect();
        });
        checks.await("travel: they are in the portal, and their search is held", LIMIT, () ->
                this.isReady() && this.isHeld() && this.isDelayOver());
        checks.then("travel: another pig enters while the border moves", () -> {
            this.checkWaiting();
            this.nether.getWorldBorder().lerpSizeBetween(BORDER_FROM, BORDER_TO, BORDER_TICKS,
                    this.nether.getGameTime());
            this.pig = this.pig();
            this.enter(this.pig);
        });
        checks.await("travel: the pig arrives in a portal of its own", LIMIT, () -> {
            this.checkHeld();
            return this.arrived(Objects.requireNonNull(this.pig).getUUID()) != null;
        });
        checks.await("travel: the player arrives while their own search is held", LIMIT, () -> {
            this.checkHeld();
            return this.player().level() == this.nether && this.isReady();
        });
        checks.then("travel: both are in the same portal, which is the only one", () -> {
            TravelProgress now = this.progress();
            check(now.built() == this.before.built() + 1, () -> "built another number of portals than one: " + now);
            check(now.departed() == this.before.departed() + 2, () -> "not each has left once: " + now);
            check(now.waiting() == 0, () -> "somebody still waits: " + now);
            check(this.nether.getWorldBorder().getLerpTime() > 0, "the border has stopped before they arrived");
            this.nether.getWorldBorder().setSize(this.borderSize);

            Entity other = Objects.requireNonNull(this.arrived(Objects.requireNonNull(this.pig).getUUID()),
                    "the pig is gone");
            checkInPortal(other);
            checkInPortal(this.player());
            check(this.corner(other).equals(this.corner(this.player())), "the two are in different portals");
            check(this.overworld.getEntity(other.getUUID()) == null, "the pig is in two levels");
            check(!this.overworld.players().contains(this.player()), "the player is in two levels");

            BlockPos at = this.corner(other);
            check(at.getX() < 0 && at.getZ() < 0 && Math.abs(at.getX() - this.exit.getX()) <= NETHER_REACH
                    && Math.abs(at.getZ() - this.exit.getZ()) <= NETHER_REACH, () ->
                    "the portal is at " + at + ", too far from " + this.exit);
            other.discard();
            this.release();
        });
        checks.await("travel: nothing is left of the journeys", LIMIT, () -> !this.hasJourneyTickets());
    }

    private void scheduleReturn(TickedChecks checks) {
        checks.then("return: the player may use the portal again", () -> {
            this.before = this.travel(this.nether).progress();
            ServerPlayer player = this.player();
            this.returnsToPortal = this.isNearPortal(player.getX() * SCALE, player.getZ() * SCALE);
            player.setPortalCooldown(0);
        });
        checks.await("return: they arrive", LIMIT, () -> this.player().level() == this.overworld && this.isReady());
        checks.then("return: in the portal they came from, if vanilla would take it", () -> {
            TravelProgress now = this.travel(this.nether).progress();
            check(now.departed() == this.before.departed() + 1, () -> "the player has not left once: " + now);
            check(now.built() == this.before.built() + (this.returnsToPortal ? 0 : 1), () ->
                    "another number of portals was built than expected: " + now);
            checkInPortal(this.player());
            check(!this.returnsToPortal || this.corner(this.player()).equals(this.portal), () ->
                    "the player has arrived at " + this.corner(this.player()));
        });
    }

    private void cleanUp() {
        this.travel(this.overworld).setGate(TravelGate.OPEN);
        this.setDelay(this.creativeDelay);
        Objects.requireNonNull(this.client).close();
        for (BlockPos pos : BlockPos.betweenClosed(this.portal.offset(-1, -1, 0),
                this.portal.offset(WIDTH, HEIGHT, 0))) {
            this.overworld.setBlock(pos, Blocks.AIR.defaultBlockState(),
                    Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
        }
    }

    private void connect() {
        this.client = TestClient.connect(NAME, this.server.getPort(), this.server.registryAccess());
    }

    /** Whether the client has its place and chunks in the level where the server has it. */
    private boolean isReady() {
        ClientView view = Objects.requireNonNull(this.client, "nobody has connected").view();
        view.checkConnected();
        ServerPlayer player = this.server.getPlayerList().getPlayerByName(NAME);
        return player != null && view.status() == ClientView.Status.READY
                && view.placement().position().equals(player.position());
    }

    private ServerPlayer player() {
        return Objects.requireNonNull(this.server.getPlayerList().getPlayerByName(NAME), NAME);
    }

    private void place(Vec3 to) {
        check(this.player().teleportTo(this.overworld, to.x, to.y, to.z, Set.of(), 0, 0, false),
                "the player was not placed");
    }

    private void setDelay(int ticks) {
        this.overworld.getGameRules().set(GameRules.PLAYERS_NETHER_PORTAL_CREATIVE_DELAY, ticks, this.server);
    }

    /** As with flint and steel, one block above the ground. */
    private void buildPortal() {
        for (BlockPos pos : BlockPos.betweenClosed(this.portal.offset(-1, -1, 0),
                this.portal.offset(WIDTH, HEIGHT, 0))) {
            this.overworld.setBlockAndUpdate(pos, Blocks.OBSIDIAN.defaultBlockState());
        }
        BlockState opening = Blocks.NETHER_PORTAL.defaultBlockState()
                .setValue(NetherPortalBlock.AXIS, Direction.Axis.X);
        for (BlockPos pos : BlockPos.betweenClosed(this.portal, this.portal.offset(WIDTH - 1, HEIGHT - 1, 0))) {
            check(this.overworld.setBlock(pos, opening, Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE),
                    "the portal was not lit");
        }
    }

    /** It doesn't walk, and ticks as any other. */
    private Mob pig() {
        Mob created = Objects.requireNonNull(EntityTypes.PIG.create(this.overworld, EntitySpawnReason.COMMAND));
        created.setNoAi(true);
        return created;
    }

    private void enter(Mob traveller) {
        traveller.snapTo(this.inPortal.x, this.inPortal.y, this.inPortal.z, 0, 0);
        check(this.overworld.addFreshEntity(traveller), "the pig was not added");
    }

    /** @param held whose search from now on is held */
    private void beginPart(UUID held) {
        this.hold = new HeldSearch(held);
        this.travel(this.overworld).setGate(this.hold);
        this.before = this.progress();
    }

    private void release() {
        if (this.hold != null) {
            this.hold.released.countDown();
        }
    }

    private void endAbandoned() {
        this.checkHeld();
        TravelProgress now = this.progress();
        check(now.built() == this.before.built() && now.departed() == this.before.departed(), () ->
                "somebody has left or a portal was built: " + now);
        this.release();
    }

    private boolean isHeld() {
        return Objects.requireNonNull(this.hold).worker.get() != null;
    }

    /** A turn has the search, and its worker is in it. */
    private void checkHeld() {
        HeldSearch held = Objects.requireNonNull(this.hold);
        VanadiumServer vanadium = Objects.requireNonNull(VanadiumServer.instance(), "Vanadium has no server");
        check(held.released.getCount() > 0 && vanadium.turns().runningTurns().stream()
                .anyMatch(turn -> turn.thread() == held.worker.get()), "the search is held by no turn");
    }

    private boolean isDelayOver() {
        ServerPlayer player = this.player();
        return player.portalProcess != null && player.portalProcess.getPortalTime() > PORTAL_DELAY;
    }

    /** The player could leave by now, and still is where they were. */
    private void checkWaiting() {
        this.checkHeld();
        check(this.player().level() == this.overworld, "the player has left before their portal");
        check(this.player().position().equals(this.inPortal), () ->
                "the player has moved to " + this.player().position());
    }

    private @Nullable Entity arrived(UUID traveller) {
        return this.nether.getEntity(traveller);
    }

    private static void checkInPortal(Entity entity) {
        check(entity.level().getBlockState(entity.blockPosition()).is(Blocks.NETHER_PORTAL), () ->
                entity.getPlainTextName() + " is in no portal at " + entity.position());
    }

    /** The lowest corner of the opening that the entity stands in. */
    private BlockPos corner(Entity entity) {
        BlockPos.MutableBlockPos corner = entity.blockPosition().mutable();
        BlockState state = entity.level().getBlockState(corner);
        for (Direction direction : new Direction[]{Direction.DOWN, Direction.WEST, Direction.NORTH}) {
            while (entity.level().getBlockState(corner.move(direction)) == state) {
                // Until the frame.
            }
            corner.move(direction.getOpposite());
        }
        return corner.immutable();
    }

    private boolean isNearPortal(double x, double z) {
        for (BlockPos pos : BlockPos.betweenClosed(this.portal, this.portal.offset(WIDTH - 1, 0, 0))) {
            if (Math.abs(pos.getX() - Math.floor(x)) <= OVERWORLD_REACH
                    && Math.abs(pos.getZ() - Math.floor(z)) <= OVERWORLD_REACH) {
                return true;
            }
        }
        return false;
    }

    /** Vanilla's types of tickets are registered, and those of journeys aren't. */
    private boolean hasJourneyTickets() {
        TicketStorage storage = this.nether.getDataStorage().computeIfAbsent(TicketStorage.TYPE);
        return ChunkPos.rangeClosed(ChunkPos.containing(this.exit), TICKET_RADIUS)
                .flatMap(pos -> storage.getTickets(pos.pack()).stream()).map(Ticket::getType)
                .anyMatch(type -> BuiltInRegistries.TICKET_TYPE.getKey(type) == null);
    }

    /** Whether no chunk on the other side is loaded, or about to be. */
    private boolean isUnloaded() {
        return ChunkPos.rangeClosed(ChunkPos.containing(this.exit), TICKET_RADIUS).allMatch(pos ->
                this.nether.getChunkSource().chunkMap.getUpdatingChunkIfPresent(pos.pack()) == null);
    }

    private TravelProgress progress() {
        return this.travel(this.overworld).progress();
    }

    private PortalTravel travel(ServerLevel level) {
        return Objects.requireNonNull(PortalTravel.of(level), "no journeys leave the level");
    }
}
