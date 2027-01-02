package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.live.ClientView;
import com.synsenetwork.vanadium.live.TestClient;
import com.synsenetwork.vanadium.live.TickedChecks;
import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.EventFactory;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.config.PrepareSpawnTask;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * A player comes back to an empty server that has paused, and to a place that was unloaded before. No level ticks until
 * the player is there, so the login itself has to bring the entities in, among them an armor stand from the files. Then
 * the server goes on. Needs a server without other players. Server thread.
 */
public final class EmptyLoginChecks {
    /**
     * After the connections of an empty server that pauses were ticked. Fabric's own events don't come then, and so no
     * step of {@link TickedChecks} runs.
     */
    public static final Event<ServerTickEvents.EndTick> PAUSED_TICK =
            EventFactory.createArrayBacked(ServerTickEvents.EndTick.class, listeners -> server -> {
                for (ServerTickEvents.EndTick listener : listeners) {
                    listener.onEndTick(server);
                }
            });

    private static final String NAME = "EmptyReturning";

    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    /** In blocks from the floor. Far from the other checks and from where players join first. */
    private static final BlockPos PLACE = new BlockPos(10_240, 0, -10_241);

    /** From the player to the armor stand, in blocks. */
    private static final int STAND_DISTANCE = 3;

    private static final int PAUSE_AFTER_SECONDS = 1;

    private static final Duration LIMIT = Duration.ofSeconds(60);

    /** From the first paused tick until the player is placed. */
    private static final Duration PAUSED_LIMIT = Duration.ofSeconds(30);

    private final DedicatedServer server;
    private final ServerLevel level;
    private final Vec3 place;
    private final ChunkPos center = ChunkPos.containing(PLACE);

    private @Nullable TestClient client;

    /** Of the armor stand, which is another object after it was loaded. */
    private @Nullable UUID stand;

    /** The fixture's own settings, to put back. */
    private boolean spawnMobs;
    private int pauseSeconds;

    /** Whether the server has our setting for the pause. */
    private boolean mayPause;

    /** The server's tick during the pause, or -1 before it. */
    private int pausedTick = -1;
    private long pausedNanos;

    /** Whether the entities were there during the pause and before the player. */
    private boolean loadedWhilePaused;

    EmptyLoginChecks(MinecraftServer server) {
        this.server = (DedicatedServer) server;
        this.level = server.overworld();
        this.place = Vec3.atBottomCenterOf(PLACE.above(this.level.getMinY() + GROUND_LAYERS));

        PAUSED_TICK.register(current -> {
            if (current == this.server && this.mayPause) {
                this.tickPaused();
            }
        });
        ServerLifecycleEvents.SERVER_STOPPING.register(_ -> this.endPausing());
        ServerLifecycleEvents.SERVER_STOPPED.register(_ -> this.closeClient());
    }

    void schedule(TickedChecks checks) {
        checks.then("empty login: connect a player", () -> {
            this.spawnMobs = this.level.getGameRules().get(GameRules.SPAWN_MOBS);
            this.level.getGameRules().set(GameRules.SPAWN_MOBS, false, this.server);
            this.connect();
        });
        checks.await("empty login: the player is in the game", LIMIT, this::isReady);
        checks.then("empty login: bring the player to a far place", () -> check(
                Objects.requireNonNull(this.player()).teleportTo(this.level, this.place.x, this.place.y, this.place.z,
                        Set.of(), 0, 0, false), "the player was not placed"));
        checks.await("empty login: the player is there", LIMIT, () -> this.isReady()
                && Objects.requireNonNull(this.player()).position().equals(this.place)
                && this.level.isPositionEntityTicking(BlockPos.containing(this.place)));
        checks.then("empty login: add an armor stand and leave", () -> {
            this.addStand();
            this.closeClient();
        });
        checks.await("empty login: the player is gone, and the place is unloaded", LIMIT, () ->
                this.server.getPlayerCount() == 0 && this.isUnloaded());

        checks.then("empty login: let the server pause", () -> {
            this.pauseSeconds = this.server.pauseWhenEmptySeconds();
            this.mayPause = true;
            this.server.setPauseWhenEmptySeconds(PAUSE_AFTER_SECONDS);
        });
        // The pause counts towards the limit of this step, which is next asked in the first tick after it.
        checks.await("empty login: the player joins the paused server, which goes on", LIMIT.plus(PAUSED_LIMIT), () -> {
            if (this.pausedTick == -1) {
                return false;
            }
            check(this.loadedWhilePaused, "the login did not wait for the entities during the pause");
            return this.isReady();
        });
        checks.then("empty login: the player is where they left", () -> {
            this.endPausing();
            Vec3 position = Objects.requireNonNull(this.player()).position();
            check(position.equals(this.place), () ->
                    "the player came back at " + position + " and not at " + this.place);
        });

        checks.then("empty login: disconnect", () -> {
            Objects.requireNonNull(this.loadedStand(), "the armor stand is gone").discard();
            this.closeClient();
        });
        checks.await("empty login: the player has left", LIMIT, () -> this.server.getPlayerCount() == 0);
        checks.then("empty login: put the rule for mobs back", () ->
                this.level.getGameRules().set(GameRules.SPAWN_MOBS, this.spawnMobs, this.server));
    }

    /** What it throws stops the server, and so ends a login that would never get any further. */
    private void tickPaused() {
        if (this.pausedTick == -1) {
            check(this.isUnloaded(), "the place was loaded again before the login");
            this.pausedTick = this.server.getTickCount();
            this.pausedNanos = System.nanoTime();
            this.connect();
            return;
        }

        check(this.server.getTickCount() == this.pausedTick, "the server ticked between two parts of the pause");
        check(System.nanoTime() - this.pausedNanos < PAUSED_LIMIT.toNanos(), () -> "the player did not join the paused "
                + "server within " + PAUSED_LIMIT.toSeconds() + " s. Entities loaded: " + this.loadedWhilePaused);
        Objects.requireNonNull(this.client).view().checkConnected();

        // The server places a player before it ticks. So this comes at least once between the end of the login's wait
        // and the player, but never if the entities were only loaded in order to place the player.
        if (this.player() == null && this.areEntitiesLoaded()) {
            this.loadedWhilePaused = true;
        }
    }

    private void addStand() {
        Entity entity = Objects.requireNonNull(
                EntityTypes.ARMOR_STAND.create(this.level, EntitySpawnReason.COMMAND));
        entity.snapTo(this.place.add(STAND_DISTANCE, 0, 0), 0, 0);
        check(this.level.addFreshEntity(entity), "the armor stand was not added");
        this.stand = entity.getUUID();
    }

    private @Nullable Entity loadedStand() {
        return this.level.getEntity(Objects.requireNonNull(this.stand));
    }

    /** Neither a chunk of the login's square is there nor its entities. */
    private boolean isUnloaded() {
        return this.loadedStand() == null
                && ChunkPos.rangeClosed(this.center, PrepareSpawnTask.PREPARE_CHUNK_RADIUS).allMatch(pos ->
                this.level.getChunkSource().getChunkNow(pos.x(), pos.z()) == null
                        && !this.level.areEntitiesLoaded(pos.pack()));
    }

    private boolean areEntitiesLoaded() {
        return this.loadedStand() != null
                && ChunkPos.rangeClosed(this.center, PrepareSpawnTask.PREPARE_CHUNK_RADIUS).allMatch(pos ->
                this.level.areEntitiesLoaded(pos.pack()));
    }

    private void connect() {
        this.client = TestClient.connect(NAME, this.server.getPort(), this.server.registryAccess());
    }

    private @Nullable ServerPlayer player() {
        return this.server.getPlayerList().getPlayerByName(NAME);
    }

    /** Whether the client has its place and chunks where the server has the player. */
    private boolean isReady() {
        ClientView view = Objects.requireNonNull(this.client).view();
        view.checkConnected();
        ServerPlayer player = this.player();
        return player != null && view.status() == ClientView.Status.READY
                && view.placement().position().equals(player.position());
    }

    /** Puts the fixture's setting back. A second call does nothing. */
    private void endPausing() {
        if (this.mayPause) {
            this.mayPause = false;
            this.server.setPauseWhenEmptySeconds(this.pauseSeconds);
        }
    }

    /** A second call does nothing. */
    private void closeClient() {
        if (this.client != null) {
            this.client.close();
        }
    }
}
