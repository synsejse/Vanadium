package com.synsenetwork.vanadium.travel;

import com.synsenetwork.vanadium.travel.EndJourneys.Journey;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.PortalProcessor;
import net.minecraft.world.entity.projectile.throwableitemprojectile.ThrownEnderpearl;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.portal.TeleportTransition;
import net.minecraft.world.level.storage.LevelData;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import java.util.Objects;

/**
 * Travel through the End portals of one level, in both directions. Vanilla has no delay there: it loads the other side
 * in the tick in which somebody touches the portal. Here the traveller stands still until that is done, whoever it is.
 * It would fall through the portal otherwise, often into lava. Meanwhile it doesn't tick and nothing but
 * {@code /kill} and the like hurts it, as if the server had waited.
 *
 * <p>It stays in its level and in the saves of that, and Minecraft builds the platform and teleports it, once. Nothing
 * of a journey is saved: who is loaded again in a portal begins another. {@link PortalTravel} owns it. Server thread.
 */
final class EndTravel implements AutoCloseable {
    private static final Logger LOGGER = LogManager.getLogger("Vanadium");

    /** In chunks around the one where somebody arrives. Block updates from the platform end within. */
    private static final int ARRIVAL_RADIUS = 1;

    private static final Component FAILURE = Component.literal("The server can't bring you to the other side of the "
            + "End portal. Join again to retry. If that doesn't help, please tell an admin.");

    /** @param spawn near which everybody arrives, apart from players who return */
    private record Destination(ServerLevel level, BlockPos spawn) {
    }

    private final ServerLevel level;
    private final SharedLoads<Destination> loads = new SharedLoads<>(EndTravel::load);
    private final EndJourneys<Entity> journeys;

    EndTravel(ServerLevel level) {
        this.level = level;
        this.journeys = new EndJourneys<>(this::arrival, this::fail,
                entity -> entity.isAlive() && entity.level() == level,
                entity -> level.tickRateManager().isEntityFrozen(entity));
    }

    private static ChunkLoad load(Destination destination) {
        ChunkPos center = ChunkPos.containing(destination.spawn());
        return new LiveChunkLoad(destination.level().getChunkSource(), center, ARRIVAL_RADIUS, ChunkStatus.FULL,
                ChunkPos.rangeClosed(center, ARRIVAL_RADIUS).toList());
    }

    private ChunkLoad arrival(Entity traveller) {
        if (this.returnsToSpawnPoint(traveller)) {
            return new PlayerReturn(this.level.getServer(), (ServerPlayer) traveller);
        }
        return this.loads.share(() -> Objects.requireNonNull(this.destination(), "the portal leads nowhere"));
    }

    private boolean returnsToSpawnPoint(Entity traveller) {
        return this.level.dimension() == Level.END && traveller instanceof ServerPlayer;
    }

    /** Null if there is no such level. */
    private @Nullable Destination destination() {
        if (this.level.dimension() != Level.END) {
            ServerLevel end = this.level.getServer().getLevel(Level.END);
            return end == null ? null : new Destination(end, ServerLevel.END_SPAWN_POINT);
        }
        LevelData.RespawnData spawn = this.level.getRespawnData();
        ServerLevel target = this.level.getServer().getLevel(spawn.dimension());
        return target == null ? null : new Destination(target, spawn.pos());
    }

    EndProgress progress() {
        return this.journeys.progress();
    }

    /** In place of the tick of an entity and its passengers. True if it must not tick, because it has to wait. */
    boolean hold(Entity entity, PortalProcessor process) {
        if (!process.isInsidePortalThisTick() || !entity.canUsePortal(false) || !this.canLeave(entity, process)) {
            this.journeys.drop(entity);
            return false;
        }

        Journey journey = this.journeys.resume(entity);
        if (journey.heldAt != null && !journey.heldAt.equals(entity.position())) {
            // Somebody has moved it. Its next tick finds out whether it is still in the portal.
            journey.heldAt = null;
            process.setAsInsidePortalThisTick(false);
            return false;
        }
        if (this.journeys.isReady(entity, journey)) {
            return false;
        }

        if (journey.heldAt == null) {
            this.endTurns(entity);
            journey.heldAt = entity.position();
        }
        this.keepWaiting(entity);
        return true;
    }

    /** Their turns would go on, and show it to players where it isn't. */
    private void endTurns(Entity entity) {
        WorldSimulation simulation = Objects.requireNonNull(WorldSimulation.of(this.level), "no simulation");
        simulation.mobs().remove(entity);
        simulation.vehicles().remove(entity);
        simulation.arrows().remove(entity);
        simulation.drops().remove(entity);
    }

    /** What would run out while the entity doesn't tick. */
    private void keepWaiting(Entity entity) {
        if (entity instanceof ServerPlayer player) {
            player.connection.resetFlyingTicks();
        }
        for (Entity rider : entity.getIndirectPassengers()) {
            if (rider instanceof ServerPlayer player) {
                player.connection.resetFlyingTicks();
            }
        }
        if (entity instanceof ThrownEnderpearl pearl && pearl.getOwner() instanceof ServerPlayer) {
            ServerPlayer.placeEnderPearlTicket(this.level, pearl.chunkPosition());
        }
    }

    /** Whether the portal is there and vanilla would let the entity through, as far as that is known before. */
    private boolean canLeave(Entity entity, PortalProcessor process) {
        if (!this.isPortalThere(process)) {
            return false;
        }
        if (this.returnsToSpawnPoint(entity)) {
            return true;
        }
        Destination destination = this.destination();
        return destination != null && this.level.isAllowedToEnterPortal(destination.level())
                && (destination.level() == this.level || entity.canTeleport(this.level, destination.level()));
    }

    private boolean isPortalThere(PortalProcessor process) {
        BlockPos entry = process.getEntryPosition();
        LevelChunk chunk = this.level.getChunkSource().getChunkNow(SectionPos.blockToSectionCoord(entry.getX()),
                SectionPos.blockToSectionCoord(entry.getZ()));
        return chunk != null && chunk.getBlockState(entry).is(Blocks.END_PORTAL);
    }

    /**
     * In place of vanilla's search for the other side.
     *
     * @return null if the entity has to stay, for now or because the portal leads nowhere
     */
    @Nullable TeleportTransition depart(Entity entity, PortalProcessor process) {
        if (!this.canLeave(entity, process)) {
            this.journeys.drop(entity);
            if (!this.isPortalThere(process)) {
                // Vanilla has started the cooldown already, and renews it for whoever stands in a portal. Who has gone
                // nowhere could never use one that is built here again.
                entity.setPortalCooldown(0);
            }
            return null;
        }

        Journey journey = this.journeys.resume(entity);
        if (!this.journeys.isReady(entity, journey)) {
            // Some move before they look at the portal. From the next tick on they are held.
            entity.setPortalCooldown(0);
            process.setAsInsidePortalThisTick(true);
            return null;
        }

        TeleportTransition transition = journey.arrival() instanceof PlayerReturn arrival ? arrival.transition()
                : process.getPortalDestination(this.level, entity);
        this.journeys.depart(entity);
        return transition;
    }

    /** False as soon as somebody has moved it. */
    boolean isHeld(Entity entity) {
        Journey journey = this.journeys.get(entity);
        return journey != null && entity.position().equals(journey.heldAt);
    }

    /**
     * Disconnects players, who are saved in the portal and try again when they join. They could do nothing while they
     * are held. Everything else goes on waiting, because it would be lost in the lava below a stronghold's portal.
     */
    private void fail(Entity traveller, ChunkLoad arrival, @Nullable RuntimeException cause) {
        Throwable thrown = cause;
        String reason = "the other side can't be loaded";
        if (arrival instanceof PlayerReturn back) {
            thrown = cause == null ? back.searchFailure() : cause;
            if (back.obstructedPlace() != null) {
                reason = "blocks fill everything above " + BlockPos.containing(back.obstructedPlace()).toShortString();
            }
        }
        LOGGER.error("{} can't leave through the End portal at {} in {}: {}. Players are disconnected and can try "
                        + "again after a new login. Others try again in {} ticks", traveller.getPlainTextName(),
                traveller.blockPosition().toShortString(), this.level.dimension().identifier(), reason,
                EndJourneys.RETRY_TICKS, thrown);

        for (Entity member : traveller.getSelfAndPassengers().toList()) {
            if (member instanceof ServerPlayer player) {
                player.connection.disconnect(FAILURE);
            }
        }
    }

    /** After the level's entities have ticked. */
    void endTick() {
        this.journeys.endTick();
    }

    /** Lets go of all chunks on the other side. Who was about to leave stays. Calling it again does nothing. */
    @Override
    public void close() {
        this.journeys.close();
    }
}
