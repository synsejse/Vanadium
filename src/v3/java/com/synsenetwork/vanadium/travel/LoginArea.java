package com.synsenetwork.vanadium.travel;

import com.synsenetwork.vanadium.save.EntitySavesAccess;
import com.synsenetwork.vanadium.save.LevelEntitiesAccess;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.network.ServerConfigurationPacketListenerImpl;
import net.minecraft.world.level.ChunkPos;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.concurrent.Future;

/**
 * The chunks around the place where a player joins, with their entities. Vanilla stops the server until the entities
 * are there. Here only the login waits. It asks for no chunk and owns no ticket: vanilla's configuration renews its
 * own in each tick, which also brings back a chunk that was lost, and it runs out after the connection has ended.
 * Server thread.
 */
public final class LoginArea {
    private static final Logger LOGGER = LogManager.getLogger("Vanadium");

    private static final Component FAILURE = Component.literal("The server can't load the place where you join. "
            + "Join again to retry. If that doesn't help, please tell an admin.");

    private final ServerLevel level;
    private final ChunkPos center;

    /** In chunks around the center, in each direction. */
    private final int radius;

    /** The server's tick at the last {@link #advance}, or -1 before the first one. */
    private int lastTick = -1;

    /** One that the last {@link #state} missed, the unreadable one if it failed. */
    private long missing = ChunkPos.INVALID_CHUNK_POS;
    private boolean unreadable;

    public LoginArea(ServerLevel level, ChunkPos center, int radius) {
        this.level = level;
        this.center = center;
        this.radius = radius;
    }

    /** In each tick of the connection that waits. Never waits itself. */
    public Future.State advance() {
        // An empty server that pauses ticks its connections, but no level that would add the entities. Its ticks don't
        // count either.
        int tick = this.level.getServer().getTickCount();
        if (tick == this.lastTick) {
            this.entities().vanadium$admitLoaded(System.nanoTime());
        }
        this.lastTick = tick;
        return this.state();
    }

    /**
     * Looks at what is there and changes nothing in the world. A failure is final: vanilla never again reads the
     * entities of a chunk where that has failed.
     */
    public Future.State state() {
        this.missing = ChunkPos.INVALID_CHUNK_POS;
        this.unreadable = false;
        for (int chunkZ = this.center.z() - this.radius; chunkZ <= this.center.z() + this.radius; chunkZ++) {
            for (int chunkX = this.center.x() - this.radius; chunkX <= this.center.x() + this.radius; chunkX++) {
                long chunk = ChunkPos.pack(chunkX, chunkZ);
                boolean hasEntities = this.level.areEntitiesLoaded(chunk);
                if (hasEntities && this.level.getChunkSource().getChunkNow(chunkX, chunkZ) != null) {
                    continue;
                }

                this.missing = chunk;
                if (!hasEntities && this.entities().vanadium$isUnreadable(chunk)) {
                    this.unreadable = true;
                    return Future.State.FAILED;
                }
            }
        }
        return this.missing == ChunkPos.INVALID_CHUNK_POS ? Future.State.SUCCESS : Future.State.RUNNING;
    }

    /** Disconnects the player with the reason, after a {@link #state} without success. The log has the chunk. */
    public void refuse(ServerConfigurationPacketListenerImpl login) {
        if (this.missing == ChunkPos.INVALID_CHUNK_POS) {
            throw new IllegalStateException("Nothing is missing where the player joins");
        }

        String reason = this.unreadable
                ? "its saved entities can't be read. An earlier message has the reason"
                : "it was unloaded before the player joined";
        LOGGER.error("{} can't join near chunk {} in {} and is disconnected, because chunk {} is missing: {}",
                login.getOwner().name(), this.center, this.level.dimension().identifier(),
                ChunkPos.unpack(this.missing), reason);
        login.disconnect(FAILURE);
    }

    private EntitySavesAccess entities() {
        return ((LevelEntitiesAccess) this.level).vanadium$entitySaves();
    }
}
