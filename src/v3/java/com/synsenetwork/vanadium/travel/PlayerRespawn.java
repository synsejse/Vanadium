package com.synsenetwork.vanadium.travel;

import com.synsenetwork.vanadium.VanadiumServer;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.Vec3;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

/**
 * The respawns of one connection's player, after a death or the end credits. Vanilla loads the place in the packet
 * that asks for it, and everybody waits. Here the player stays as they are until a {@link RespawnWait} has prepared
 * it, and then vanilla handles the packet. So it alone moves the player and spends the charge of an anchor, once.
 *
 * <p>One per connection, which closes it when the player leaves. Nothing of a wait is saved: who leaves the server
 * asks again after the next login. If the place can't be loaded or is built over up to the top of the level, the player
 * is disconnected with the reason. Server thread.
 */
public final class PlayerRespawn implements AutoCloseable {
    private static final Logger LOGGER = LogManager.getLogger("Vanadium");

    /** In chunks around the new player, for the second until their own tickets are there. */
    private static final int ARRIVAL_RADIUS = 1;

    private static final Component FAILURE = Component.literal("The server can't load the place where you respawn. "
            + "Join again to retry. If that doesn't help, please tell an admin.");
    private static final Component OBSTRUCTED = Component.literal("The place where you respawn is blocked. "
            + "Join again to retry. If that doesn't help, please tell an admin.");

    /**
     * @param player      who asked. Another one on the same connection has to ask again
     * @param preparation loads the place and looks at it. The request closes it
     * @param respawn     vanilla's handling of the packet
     */
    private record Request(ServerPlayer player, RespawnWait<RespawnDestination> preparation, Runnable respawn) {
    }

    private final MinecraftServer server;
    private final ServerGamePacketListenerImpl listener;
    private @Nullable Request request;

    public PlayerRespawn(MinecraftServer server, ServerGamePacketListenerImpl listener) {
        this.server = server;
        this.listener = listener;
    }

    /** When the server stops, before it waits for its chunks: no search may ask for more of them. */
    public static void closeAll(MinecraftServer server) {
        // A server that fails to start stops without one.
        if (server.getPlayerList() == null) {
            return;
        }
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            ((RespawnAccess) player.connection).vanadium$respawn().close();
        }
    }

    public boolean isWaiting() {
        return this.request != null;
    }

    /**
     * When the client asks for a respawn. If everything is loaded it happens at once. Who already waits goes on with
     * that, however often the client asks.
     *
     * @param respawn vanilla's handling of the packet
     */
    public void ask(Runnable respawn) {
        ServerPlayer player = this.listener.player;
        if (VanadiumServer.instance() == null || !canRespawn(player)) {
            respawn.run();
            return;
        }

        if (this.request == null || this.request.player() != player) {
            this.close();
            this.request = new Request(player, new RespawnWait<>(new LiveRespawnHost(this.server, player)), respawn);
        }
        this.advance();
    }

    /** In each tick of the connection: respawns the player once the place is ready. */
    public void advance() {
        Request current = this.request;
        if (current == null || !this.listener.isAcceptingMessages()) {
            return;
        }
        if (this.listener.player != current.player() || !canRespawn(current.player())) {
            this.close();
            return;
        }

        switch (current.preparation().advance()) {
            case RUNNING -> {
            }
            case SUCCESS -> this.respawn(current);
            case FAILED, CANCELLED -> this.fail(current);
        }
    }

    /**
     * Minecraft's client can ask once per death screen, so a player who stayed could do nothing any more. After a new
     * login the client shows that screen again.
     */
    private void fail(Request failed) {
        Vec3 obstructed = failed.preparation().obstructedPlace();
        if (obstructed != null) {
            LOGGER.error("{} can't respawn, because nothing is free at or above {} in {}. They are disconnected and "
                    + "can try again after a new login", failed.player().getPlainTextName(),
                    BlockPos.containing(obstructed).toShortString(),
                    this.server.findRespawnDimension().dimension().identifier());
            this.close();
            this.listener.disconnect(OBSTRUCTED);
            return;
        }

        LOGGER.error("{} can't respawn, because the chunks there can't be loaded. They are disconnected and can try "
                + "again after a new login", failed.player().getPlainTextName(), failed.preparation().searchFailure());
        this.close();
        this.listener.disconnect(FAILURE);
    }

    private void respawn(Request prepared) {
        try {
            prepared.respawn().run();
            ServerPlayer player = this.listener.player;
            if (player != prepared.player()) {
                player.level().getChunkSource().addTicketWithRadius(TicketType.PLAYER_SPAWN,
                        ChunkPos.containing(player.blockPosition()), ARRIVAL_RADIUS);
            }
        } finally {
            this.close();
        }
    }

    /** As vanilla's handler decides it. */
    private static boolean canRespawn(ServerPlayer player) {
        return player.wonGame || player.getHealth() <= 0;
    }

    /** The prepared place around the world's spawn, or null if vanilla has to look for one itself. */
    public @Nullable Vec3 worldSpawnPlace() {
        return this.request == null ? null : this.request.preparation().worldSpawnPlace();
    }

    /** Lets go of all chunks. The player stays as they are. Calling it again does nothing. */
    @Override
    public void close() {
        if (this.request != null) {
            this.request.preparation().close();
            this.request = null;
        }
    }
}
