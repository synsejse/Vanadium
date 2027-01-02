package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.live.ClientView;
import com.synsenetwork.vanadium.live.Observation.ActionsAcknowledged;
import com.synsenetwork.vanadium.live.Observation.BlockChanged;
import com.synsenetwork.vanadium.live.TestClient;
import com.synsenetwork.vanadium.live.TickedChecks;
import net.fabricmc.fabric.api.entity.event.v1.ServerPlayerEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.Connection;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerConfigurationPacketListenerImpl;
import net.minecraft.server.network.config.PrepareSpawnTask;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.time.Duration;
import java.util.Objects;
import java.util.Set;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * A player comes back to a place at negative coordinates where the entities of one chunk, at the corner of the login's
 * square, are held back. The login stays in its configuration while another player breaks a flower and gets the answer.
 * After the release the player joins where they left. A second login ends while it waits, and only the one after it
 * brings the player back. A third one hears that the entities can't be read: it alone is refused, with an explanation,
 * and the player gets in again once they can be.
 */
final class LoginEntityChecks {
    private static final String NAME = "Returning";
    private static final String NEIGHBOUR = "Gardener";

    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    /** In blocks from the floor. Far from the other checks, and out of each other's view. */
    private static final BlockPos PLACE = new BlockPos(-6400, 0, -6401);
    private static final BlockPos GARDEN = new BlockPos(-6136, 0, -6392);

    /** From the gardener, in blocks. They reach the flower, but don't pick its drop up. */
    private static final int FLOWER_DISTANCE = 3;

    /** Further than a drop gets from its block, in blocks. */
    private static final double DROP_DISTANCE = 4;

    /** How the client's failure begins if the server gave a reason, and didn't just close the connection. */
    private static final String KICKED = "the server kicked the player: ";

    /** What vanilla says about any failure during the configuration. */
    private static final Component GENERAL_REASON =
            Component.translatable("multiplayer.disconnect.configuration_error");

    private static final Duration LIMIT = Duration.ofSeconds(60);

    /** For a step during a hold. */
    private static final Duration HELD_LIMIT = Duration.ofSeconds(30);

    private final MinecraftServer server;
    private final ServerLevel level;
    private final Vec3 place;
    private final Vec3 garden;
    private final BlockPos flower;

    /** The chunk in the middle of the login's square, and the one whose entities are held. */
    private final ChunkPos center = ChunkPos.containing(PLACE);
    private final ChunkPos corner = new ChunkPos(this.center.x() + PrepareSpawnTask.PREPARE_CHUNK_RADIUS,
            this.center.z() + PrepareSpawnTask.PREPARE_CHUNK_RADIUS);

    private @Nullable TestClient client;
    private @Nullable TestClient neighbour;

    /** Of the last login that had to wait. */
    private @Nullable HeldLoginEntities held;

    /** The server's end of the login that is given up. */
    private @Nullable Connection abandoned;

    /** How often the player has come into the game. */
    private int joins;

    /** What the gardener is asked about came after it. */
    private long mark;

    /** The number of the break. */
    private int sequence;

    LoginEntityChecks(MinecraftServer server) {
        this.server = server;
        this.level = server.overworld();
        int groundY = this.level.getMinY() + GROUND_LAYERS;
        this.place = Vec3.atBottomCenterOf(PLACE.above(groundY));
        this.garden = Vec3.atBottomCenterOf(GARDEN.above(groundY));
        this.flower = GARDEN.above(groundY).east(FLOWER_DISTANCE);

        ServerPlayerEvents.JOIN.register(player -> {
            if (player.getGameProfile().name().equals(NAME)) {
                this.joins++;
            }
        });
        ServerLifecycleEvents.SERVER_STOPPING.register(_ -> {
            if (this.held != null) {
                this.held.release();
            }
        });
        ServerLifecycleEvents.SERVER_STOPPED.register(_ -> {
            close(this.client);
            close(this.neighbour);
        });
    }

    private static void close(@Nullable TestClient client) {
        if (client != null) {
            client.close();
        }
    }

    void schedule(TickedChecks checks) {
        checks.then("login entities: connect two players", () -> {
            this.client = this.connect(NAME);
            this.neighbour = this.connect(NEIGHBOUR);
        });
        checks.await("login entities: both are in the game", LIMIT, () ->
                this.isReady(NAME, this.client) && this.isReady(NEIGHBOUR, this.neighbour));
        checks.then("login entities: bring them to their places", () -> {
            this.place(NAME, this.place);
            this.place(NEIGHBOUR, this.garden);
        });
        checks.await("login entities: both are there", LIMIT, () ->
                this.isAt(NAME, this.client, this.place) && this.isAt(NEIGHBOUR, this.neighbour, this.garden));
        checks.then("login entities: plant a flower", this::plantFlower);
        this.scheduleLeave(checks, "login entities");

        this.scheduleHeldLogin(checks, "held login");
        this.scheduleBreak(checks, "held login", this::checkPending);
        checks.then("held login: release the entities", this::release);
        this.scheduleJoin(checks, "held login", 2);
        this.scheduleLeave(checks, "held login");

        this.scheduleHeldLogin(checks, "abandoned login");
        checks.then("abandoned login: disconnect", () -> {
            this.checkPending();
            this.abandoned = Objects.requireNonNull(this.pendingConnection(), "the server has no such login");
            Objects.requireNonNull(this.client).close();
        });
        checks.await("abandoned login: the server drops the connection", HELD_LIMIT, () -> {
            Objects.requireNonNull(this.held).checkHeld();
            return !this.server.getConnection().getConnections().contains(this.abandoned);
        });
        checks.then("abandoned login: release the entities", this::release);
        // If the old login still placed the player, this one would be a duplicate, or the joins one too many.
        checks.then("abandoned login: come back", () -> this.client = this.connect(NAME));
        this.scheduleJoin(checks, "abandoned login", 3);
        checks.then("unreadable login: plant another flower", this::plantFlower);
        this.scheduleLeave(checks, "abandoned login");

        this.scheduleHeldLogin(checks, "unreadable login");
        checks.then("unreadable login: the entities can't be read", () -> {
            this.checkPending();
            Objects.requireNonNull(this.held).failRead();
        });
        checks.await("unreadable login: the server drops the connection", HELD_LIMIT, () -> {
            Objects.requireNonNull(this.held).checkHeld();
            return Objects.requireNonNull(this.client).view().status() == ClientView.Status.CLOSED
                    && this.pendingConnection() == null;
        });
        checks.then("unreadable login: the player was told why", this::checkExplained);
        // The failure is the one login's. The server goes on for who is there.
        this.scheduleBreak(checks, "unreadable login", this::checkRefused);
        checks.then("unreadable login: release the entities", this::release);
        checks.then("unreadable login: come back", () -> {
            close(this.client);
            this.client = this.connect(NAME);
        });
        this.scheduleJoin(checks, "unreadable login", 4);

        checks.then("login entities: disconnect", () -> {
            this.level.getEntitiesOfClass(ItemEntity.class, new AABB(this.flower).inflate(DROP_DISTANCE),
                    drop -> drop.getItem().is(Items.POPPY)).forEach(ItemEntity::discard);
            close(this.client);
            close(this.neighbour);
        });
        checks.await("login entities: both have left", LIMIT, () ->
                this.player(NAME) == null && this.player(NEIGHBOUR) == null);
    }

    private void scheduleLeave(TickedChecks checks, String part) {
        checks.then(part + ": leave the server", () -> close(this.client));
        checks.await(part + ": the player is gone", LIMIT, () -> this.player(NAME) == null);
    }

    /** Up to where only the held entities keep the player out of the game. */
    private void scheduleHeldLogin(TickedChecks checks, String part) {
        checks.then(part + ": hold the entities and connect", () -> {
            this.held = new HeldLoginEntities(this.level, this.corner);
            this.held.begin();
            this.client = this.connect(NAME);
        });
        checks.await(part + ": it waits for the entities alone", LIMIT, () -> {
            this.checkNotJoined();
            return Objects.requireNonNull(this.held).hasRefused() && this.isRestLoaded()
                    && this.pendingConnection() != null;
        });
    }

    /** @param checkLogin that the login is still where it was */
    private void scheduleBreak(TickedChecks checks, String part, Runnable checkLogin) {
        checks.then(part + ": the other player breaks the flower", () -> {
            checkLogin.run();
            TestClient gardener = Objects.requireNonNull(this.neighbour);
            this.mark = gardener.view().mark();
            this.sequence = gardener.startBreaking(this.flower, Direction.UP);
        });
        checks.await(part + ": the other player gets the answer", HELD_LIMIT, () -> {
            checkLogin.run();
            return this.isFlowerGone();
        });
    }

    private void scheduleJoin(TickedChecks checks, String part, int expectedJoins) {
        checks.await(part + ": the player joins", LIMIT, () -> this.isReady(NAME, this.client));
        checks.then(part + ": once, and where they left", () -> {
            check(this.joins == expectedJoins, () ->
                    "the player has joined " + this.joins + " times and not " + expectedJoins);
            ServerPlayer player = Objects.requireNonNull(this.player(NAME));
            check(player.level() == this.level && player.position().equals(this.place), () ->
                    "the player came back at " + player.position() + " and not at " + this.place);
        });
    }

    private TestClient connect(String name) {
        return TestClient.connect(name, this.server.getPort(), this.server.registryAccess());
    }

    private @Nullable ServerPlayer player(String name) {
        return this.server.getPlayerList().getPlayerByName(name);
    }

    private void place(String name, Vec3 to) {
        check(Objects.requireNonNull(this.player(name), name).teleportTo(this.level, to.x, to.y, to.z, Set.of(), 0, 0,
                false), name + " was not placed");
    }

    private void plantFlower() {
        check(this.level.setBlockAndUpdate(this.flower, Blocks.POPPY.defaultBlockState()),
                "the flower was not planted");
    }

    /** Whether the client has its place and chunks where the server has the player. */
    private boolean isReady(String name, @Nullable TestClient client) {
        ClientView view = Objects.requireNonNull(client, "nobody has connected").view();
        view.checkConnected();
        ServerPlayer player = this.player(name);
        return player != null && view.status() == ClientView.Status.READY
                && view.placement().position().equals(player.position());
    }

    /** Whether the player is there, and the client hears of changes to the blocks around them. */
    private boolean isAt(String name, @Nullable TestClient client, Vec3 spot) {
        if (!this.isReady(name, client)) {
            return false;
        }

        ServerPlayer player = Objects.requireNonNull(this.player(name));
        BlockPos block = BlockPos.containing(spot);
        return player.position().equals(spot) && this.level.isPositionEntityTicking(block)
                && this.level.getChunkSource().chunkMap.getPlayers(ChunkPos.containing(block), false).contains(player);
    }

    /** All chunks of the login's square are there, and the entities of all but the held one. */
    private boolean isRestLoaded() {
        return ChunkPos.rangeClosed(this.center, PrepareSpawnTask.PREPARE_CHUNK_RADIUS).allMatch(pos ->
                this.level.getChunkSource().getChunkNow(pos.x(), pos.z()) != null
                        && (pos.equals(this.corner) || this.level.areEntitiesLoaded(pos.pack())));
    }

    /** The server's end of the player's login while it is in its configuration, or null. */
    private @Nullable Connection pendingConnection() {
        for (Connection connection : this.server.getConnection().getConnections()) {
            if (connection.getPacketListener() instanceof ServerConfigurationPacketListenerImpl configuration
                    && configuration.getOwner().name().equals(NAME)) {
                return connection;
            }
        }
        return null;
    }

    /** The hold goes on, and the client is connected but was not sent into the game. */
    private void checkNotJoined() {
        Objects.requireNonNull(this.held).checkHeld();
        ClientView view = Objects.requireNonNull(this.client).view();
        view.checkConnected();
        ClientView.Status status = view.status();
        check(status != ClientView.Status.LOADING && status != ClientView.Status.READY,
                "the login went on without the entities");
        check(this.player(NAME) == null, "the player was placed without the entities");
    }

    private void checkPending() {
        this.checkNotJoined();
        check(this.pendingConnection() != null, "the login is no longer in its configuration");
    }

    /** The hold goes on, and the refused login has not come into the game after all. */
    private void checkRefused() {
        Objects.requireNonNull(this.held).checkHeld();
        check(this.pendingConnection() == null, "the refused login is still in its configuration");
        check(this.player(NAME) == null, "the refused player was placed");
    }

    /** The client shows the first reason that it gets, which has to say more than vanilla's. */
    private void checkExplained() {
        this.checkRefused();
        IOException failure = Objects.requireNonNull(Objects.requireNonNull(this.client).view().failure(),
                "the client has no reason");
        String message = failure.getMessage();
        check(message.startsWith(KICKED) && !message.substring(KICKED.length()).isBlank(), () ->
                "the player was not told why: " + message);
        check(!message.equals(KICKED + GENERAL_REASON.getString()), () ->
                "the player only got the general reason: " + message);
    }

    private void release() {
        HeldLoginEntities entities = Objects.requireNonNull(this.held);
        entities.checkHeld();
        entities.release();
    }

    private boolean isFlowerGone() {
        ClientView view = Objects.requireNonNull(this.neighbour).view();
        view.checkConnected();
        return this.level.getBlockState(this.flower).isAir()
                && view.find(this.mark, ActionsAcknowledged.class, done -> done.sequence() >= this.sequence) != null
                && view.find(this.mark, BlockChanged.class, change ->
                change.block().equals(this.flower) && change.state().isAir()) != null;
    }
}
