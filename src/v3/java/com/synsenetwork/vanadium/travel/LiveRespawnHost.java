package com.synsenetwork.vanadium.travel;

import com.synsenetwork.vanadium.mixin.server.level.RespawnPointInvoker;
import com.synsenetwork.vanadium.mixin.server.level.SpawnHeightInvoker;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.PlayerSpawnFinder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;

/** The live levels in which one player can respawn. Vanilla's own code finds the places. Server thread. */
final class LiveRespawnHost implements RespawnHost<RespawnDestination> {
    /**
     * In blocks along x and z. Vanilla looks for a place up to 2 blocks from a bed and one more for what sticks out of
     * its block. An anchor that loses a charge tells its neighbours and the comparators behind them.
     */
    private static final int REACH = 4;

    /** Chunks with a ticket each, so that none beyond them is loaded for the player. */
    private record Surroundings(List<LiveChunkLoad> loads) implements ChunkLoad {
        private static Surroundings of(ServerLevel level, BlockPos center) {
            ChunkPos from = ChunkPos.containing(center.offset(-REACH, 0, -REACH));
            ChunkPos to = ChunkPos.containing(center.offset(REACH, 0, REACH));
            return new Surroundings(ChunkPos.rangeClosed(from, to).map(pos ->
                    new LiveChunkLoad(level.getChunkSource(), pos, 0, ChunkStatus.FULL, List.of(pos))).toList());
        }

        @Override
        public Future.State state() {
            Future.State combined = Future.State.SUCCESS;
            for (LiveChunkLoad load : this.loads) {
                // All of them each time, because the first call for each is what asks for it.
                Future.State state = load.state();
                if (state == Future.State.FAILED || state == Future.State.CANCELLED) {
                    return state;
                }
                if (state == Future.State.RUNNING) {
                    combined = state;
                }
            }
            return combined;
        }

        @Override
        public void close() {
            this.loads.forEach(LiveChunkLoad::close);
        }
    }

    private static final Surroundings NOTHING = new Surroundings(List.of());

    private final MinecraftServer server;
    private final ServerPlayer player;

    LiveRespawnHost(MinecraftServer server, ServerPlayer player) {
        this.server = server;
        this.player = player;
    }

    @Override
    public RespawnDestination destination() {
        return RespawnDestination.of(this.server, this.player);
    }

    @Override
    public ChunkLoad loadSpawnPoint(RespawnDestination destination) {
        return destination.spawnPointLevel() == null ? NOTHING
                : Surroundings.of(destination.spawnPointLevel(), destination.config().respawnData().pos());
    }

    @Override
    public boolean hasPlaceAtSpawnPoint(RespawnDestination destination) {
        return destination.spawnPointLevel() != null && RespawnPointInvoker.vanadium$findPlace(
                destination.spawnPointLevel(), destination.config(), false).isPresent();
    }

    /** In an adventure map vanilla reads the blocks there in the call, and otherwise loads each place itself. */
    @Override
    public ChunkLoad loadWorldSpawn(RespawnDestination destination) {
        return destination.gameType() == GameType.ADVENTURE
                ? Surroundings.of(destination.worldSpawnLevel(), destination.worldSpawn().pos()) : NOTHING;
    }

    @Override
    public CompletableFuture<Vec3> findWorldSpawn(RespawnDestination destination) {
        return PlayerSpawnFinder.findSpawn(destination.worldSpawnLevel(), destination.worldSpawn().pos());
    }

    @Override
    public ChunkLoad loadArrival(RespawnDestination destination, Vec3 place) {
        return Surroundings.of(destination.worldSpawnLevel(), BlockPos.containing(place));
    }

    /** Vanilla's last resort leaves a place as it is that still has ground, also one that it chose itself. */
    @Override
    public boolean isFree(RespawnDestination destination, Vec3 place) {
        return destination.worldSpawnLevel().getWorldBorder().isWithinBounds(place)
                && place.equals(this.findLastResort(destination, place));
    }

    /**
     * Outside the world border too, as vanilla's search can end there when the border is tiny. Vanilla's code gives up
     * at the top of the level, whether or not it is free there.
     */
    @Override
    public @Nullable Vec3 findLastResort(RespawnDestination destination, Vec3 place) {
        ServerLevel level = destination.worldSpawnLevel();
        Vec3 settled = SpawnHeightInvoker.vanadium$settle(level, BlockPos.containing(place));
        return level.noCollision(null, EntityTypes.PLAYER.getDimensions().makeBoundingBox(settled), true)
                ? settled : null;
    }
}
