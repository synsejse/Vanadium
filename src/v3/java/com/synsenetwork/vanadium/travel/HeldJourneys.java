package com.synsenetwork.vanadium.travel;

import com.synsenetwork.vanadium.travel.EndJourneys.FailureListener;
import com.synsenetwork.vanadium.travel.EndJourneys.Journey;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.PortalProcessor;
import net.minecraft.world.entity.projectile.throwableitemprojectile.ThrownEnderpearl;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.function.Function;

/**
 * The journeys of entities that stand still until the other side is ready, because vanilla has no delay in their
 * portal. They don't tick meanwhile. {@link EndTravel} has one for End portals, and
 * {@link com.synsenetwork.vanadium.gateway.GatewayTravel} one for End gateways. Server thread.
 */
public final class HeldJourneys implements AutoCloseable {
    private final ServerLevel level;
    private final EndJourneys<Entity> journeys;

    /**
     * @param level    the one that the travellers leave
     * @param arrivals what a traveller needs on the other side. Asks for nothing yet
     */
    public HeldJourneys(ServerLevel level, Function<Entity, ChunkLoad> arrivals, FailureListener<Entity> onFailure) {
        this.level = level;
        this.journeys = new EndJourneys<>(arrivals, onFailure, entity -> entity.isAlive() && entity.level() == level,
                entity -> level.tickRateManager().isEntityFrozen(entity));
    }

    public EndProgress progress() {
        return this.journeys.progress();
    }

    /** In place of the tick of an entity in a portal that it can use. True if it must not tick, because it waits. */
    public boolean hold(Entity entity, PortalProcessor process) {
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

    /**
     * When vanilla asks for the other side. Who gets it leaves right away, and {@link #depart} follows.
     *
     * @return what has been prepared, or null if the entity has to stay for now
     */
    public @Nullable ChunkLoad arrival(Entity entity, PortalProcessor process) {
        Journey journey = this.journeys.resume(entity);
        if (this.journeys.isReady(entity, journey)) {
            return journey.arrival();
        }
        // Some move before they look at the portal. From the next tick on they are held.
        entity.setPortalCooldown(0);
        process.setAsInsidePortalThisTick(true);
        return null;
    }

    public void depart(Entity entity) {
        this.journeys.depart(entity);
    }

    /** When the entity can't or doesn't want to go any more. Does nothing for who has no journey. */
    public void drop(Entity entity) {
        this.journeys.drop(entity);
    }

    /** False as soon as somebody has moved it. */
    public boolean isHeld(Entity entity) {
        Journey journey = this.journeys.get(entity);
        return journey != null && entity.position().equals(journey.heldAt);
    }

    /** After the level's entities have ticked. */
    public void endTick() {
        this.journeys.endTick();
    }

    /** Lets go of all chunks on the other side. Who was about to leave stays. Calling it again does nothing. */
    @Override
    public void close() {
        this.journeys.close();
    }
}
