package com.synsenetwork.vanadium.travel;

import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.portal.TeleportTransition;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Future;

/**
 * The way back from the End of one player who has seen the credits. It leads to where the player would respawn, so a
 * {@link RespawnWait} prepares it. Who hasn't seen them gets a new body after them, from {@link PlayerRespawn}. Server
 * thread.
 */
final class PlayerReturn implements ChunkLoad {
    /** In chunks around the player, for the second until their own tickets are there. */
    private static final int ARRIVAL_RADIUS = 1;

    private final ServerPlayer player;
    private final LiveRespawnHost host;
    private final RespawnWait<RespawnDestination> preparation;

    PlayerReturn(MinecraftServer server, ServerPlayer player) {
        this.player = player;
        this.host = new LiveRespawnHost(server, player);
        this.preparation = new RespawnWait<>(this.host);
    }

    @Override
    public Future.State state() {
        return this.preparation.advance();
    }

    /** Why the search failed, or null if it didn't. */
    @Nullable Throwable searchFailure() {
        return this.preparation.searchFailure();
    }

    /** See {@link RespawnWait#obstructedPlace}. */
    @Nullable Vec3 obstructedPlace() {
        return this.preparation.obstructedPlace();
    }

    /** Right after {@link #state} says that all is there. Spends no charge of an anchor, as in vanilla. */
    TeleportTransition transition() {
        RespawnDestination destination = this.host.destination();
        if (this.host.hasPlaceAtSpawnPoint(destination)) {
            return this.player.findRespawnPositionAndUseSpawnBlock(false, PlayerReturn::keepArrival);
        }

        // What vanilla would return, but it stops the server to look for another place.
        Vec3 place = Objects.requireNonNull(this.preparation.worldSpawnPlace(), "no place to return to");
        boolean isMissingSpawnPoint = destination.spawnPointLevel() != null;
        return new TeleportTransition(destination.worldSpawnLevel(), Vec3.atBottomCenterOf(BlockPos.containing(place)),
                Vec3.ZERO, destination.worldSpawn().yaw(), destination.worldSpawn().pitch(), isMissingSpawnPoint, false,
                Set.of(), PlayerReturn::keepArrival);
    }

    private static void keepArrival(Entity arrived) {
        if (arrived instanceof ServerPlayer player) {
            player.level().getChunkSource().addTicketWithRadius(TicketType.PLAYER_SPAWN,
                    ChunkPos.containing(player.blockPosition()), ARRIVAL_RADIUS);
        }
    }

    @Override
    public void close() {
        this.preparation.close();
    }
}
