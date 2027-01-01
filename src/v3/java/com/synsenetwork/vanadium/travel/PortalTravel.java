package com.synsenetwork.vanadium.travel;

import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.gateway.GatewayTravel;
import com.synsenetwork.vanadium.mixin.world.level.block.PortalTravelInvoker;
import com.synsenetwork.vanadium.travel.Journey.Stage;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.protocol.game.ClientboundMoveVehiclePacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.BlockUtil;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.PortalProcessor;
import net.minecraft.world.entity.PositionMoveRotation;
import net.minecraft.world.entity.Relative;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.NetherPortalBlock;
import net.minecraft.world.level.block.Portal;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.portal.TeleportTransition;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.Objects;

/**
 * Travel through the Nether portals of one level. {@link EndTravel} has those to and from the End, and
 * {@link GatewayTravel} those through End gateways. Vanilla loads and searches the other side within the tick in which
 * somebody leaves, and everybody waits for it. Here each traveller has a {@link Journey} that prepares the other side
 * while the game goes on, and leaves once that is done. Minecraft still teleports it, so there is one of it at any
 * time, in one level, and in that one's saves.
 *
 * <p>A player walks about meanwhile, and the preparation begins while vanilla's delay in the portal still runs. Who has
 * no such delay stands still instead, because it might fall out of the portal before the other side is there.
 *
 * <p>One per level that is left, which closes it. Server thread.
 */
public final class PortalTravel implements AutoCloseable {
    /** Vanilla's limit for an opening, in blocks. */
    private static final int MAX_PORTAL_SIZE = 21;

    /** To the level on the other side. */
    private record Route(LiveArrivals arrivals, Journeys<Entity> journeys) {
    }

    private final VanadiumServer server;
    private final ServerLevel level;
    private final EndTravel end;
    private final GatewayTravel gateways;

    /** Null until somebody travels. */
    private @Nullable Route route;
    private TravelGate gate = TravelGate.OPEN;
    private boolean closed;

    public PortalTravel(VanadiumServer server, ServerLevel level) {
        this.server = server;
        this.level = level;
        this.end = new EndTravel(level);
        this.gateways = new GatewayTravel(level);
    }

    /** The level's, or null before it starts and after it has closed. */
    public static @Nullable PortalTravel of(ServerLevel level) {
        WorldSimulation simulation = WorldSimulation.of(level);
        return simulation == null || simulation.travel().closed ? null : simulation.travel();
    }

    /** Whether vanilla must ask {@link #depart} for the other side. Other portals are vanilla's alone. */
    public static boolean isPrepared(PortalProcessor process) {
        return isNether(process) || isEnd(process) || isGateway(process);
    }

    public static boolean isNether(PortalProcessor process) {
        return process.isSamePortal((Portal) Blocks.NETHER_PORTAL);
    }

    private static boolean isEnd(PortalProcessor process) {
        return process.isSamePortal((Portal) Blocks.END_PORTAL);
    }

    private static boolean isGateway(PortalProcessor process) {
        return process.isSamePortal((Portal) Blocks.END_GATEWAY);
    }

    /** For searches that begin from now on. Only for tests. */
    public void setGate(TravelGate gate) {
        this.gate = gate;
    }

    public TravelProgress progress() {
        return this.route == null ? new TravelProgress(0, 0, 0, 0, 0) : this.route.journeys().progress();
    }

    /** Of the journeys through End portals. */
    public EndProgress endProgress() {
        return this.end.progress();
    }

    /** Of the journeys through End gateways. */
    public EndProgress gatewayProgress() {
        return this.gateways.progress();
    }

    /**
     * In place of an entity's tick, and that of its passengers. True if it stands in a portal whose other side isn't
     * ready, and so must not tick. Players are asked for in {@link #holdPlayer}.
     */
    public boolean hold(Entity entity) {
        PortalProcessor process = entity.portalProcess;
        if (process != null && isEnd(process)) {
            return !(entity instanceof Player) && this.end.hold(entity, process);
        }
        if (process != null && isGateway(process)) {
            return !(entity instanceof Player) && this.gateways.hold(entity, process);
        }
        if (process == null || !process.isInsidePortalThisTick() || !isNether(process)
                || !entity.canUsePortal(false) || !canStandStill(entity)) {
            return false;
        }
        Route route = this.openRoute();
        Departure departure = route == null ? null : this.departure(route, entity, process);
        if (route == null || departure == null) {
            return false;
        }

        Journey journey = route.journeys().resume(entity, entity.getUUID(), departure);
        if (journey.heldAt == null) {
            journey.heldAt = entity.position();
            // Their turns would go on, and show it to players where it isn't.
            WorldSimulation simulation = Objects.requireNonNull(WorldSimulation.of(this.level), "no simulation");
            simulation.mobs().remove(entity);
            simulation.arrows().remove(entity);
        } else if (!journey.heldAt.equals(entity.position())) {
            // Somebody has moved it. Its next tick finds out whether it is still in the portal.
            journey.heldAt = null;
            process.setAsInsidePortalThisTick(false);
            return false;
        }
        return journey.stage != Stage.REFUSED && !route.journeys().confirm(journey);
    }

    /**
     * In place of the part of a player's tick that belongs to their connection, which is the one that looks at portals.
     * True if the player stands in an End portal or gateway whose other side isn't ready. In a Nether portal players go
     * on.
     */
    public boolean holdPlayer(ServerPlayer player) {
        PortalProcessor process = player.portalProcess;
        if (process == null) {
            return false;
        }
        return isEnd(process) ? this.end.hold(player, process)
                : isGateway(process) && this.gateways.hold(player, process);
    }

    /** Whether the entity, or what it rides, stands still in an End portal. */
    public boolean isHeldInEndPortal(Entity entity) {
        Entity vehicle = entity.getRootVehicle();
        return vehicle.portalProcess != null && this.end.isHeld(vehicle);
    }

    /** Whether the entity, or what it rides, stands still in an End portal or an End gateway. */
    public boolean isHeld(Entity entity) {
        Entity vehicle = entity.getRootVehicle();
        return vehicle.portalProcess != null && (this.end.isHeld(vehicle) || this.gateways.isHeld(vehicle));
    }

    /**
     * In place of a move that a player's client has sent. True if the player is held, who can only look around then.
     * Their client learns where they are if it has them elsewhere.
     */
    public boolean refuseMove(ServerPlayer player, Vec3 to, float yRot, float xRot) {
        if (player.isPassenger() || !this.isHeld(player)) {
            return false;
        }
        player.absSnapRotationTo(Mth.wrapDegrees(yRot), Mth.wrapDegrees(xRot));
        if (!to.equals(player.position())) {
            player.connection.teleport(new PositionMoveRotation(player.position(), Vec3.ZERO, 0, 0),
                    Relative.ROTATION);
        }
        return true;
    }

    /** As {@link #refuseMove}, for what the player rides. */
    public boolean refuseVehicleMove(ServerPlayer player, Vec3 to) {
        Entity vehicle = player.getRootVehicle();
        if (vehicle == player || !this.isHeld(vehicle)) {
            return false;
        }
        // The client answers each correction with the place it was given, which must not lead to the next one.
        if (!to.equals(vehicle.position())) {
            player.connection.send(ClientboundMoveVehiclePacket.fromEntity(vehicle));
        }
        return true;
    }

    /** Before vanilla counts a tick in the portal: lets the other side load while a player's delay still runs. */
    public void prepare(Entity entity, PortalProcessor process) {
        if (!(entity instanceof Player) || !process.isInsidePortalThisTick() || !entity.canUsePortal(false)) {
            return;
        }
        Route route = this.openRoute();
        if (route == null || route.journeys().ask(entity) != null) {
            return;
        }

        Departure departure = this.departure(route, entity, process);
        if (departure != null) {
            route.journeys().begin(entity, entity.getUUID(), departure).isPreparation = true;
        }
    }

    /**
     * In place of vanilla's search for the other side, once the entity's delay in the portal is over.
     *
     * @return null if it has to stay. Without a portal cooldown it asks again in the next tick, if it is still there
     */
    public @Nullable TeleportTransition depart(Entity entity, PortalProcessor process) {
        if (isEnd(process)) {
            return this.end.depart(entity, process);
        }
        if (isGateway(process)) {
            return this.gateways.depart(entity, process);
        }
        Route route = this.openRoute();
        if (route == null) {
            return null;
        }
        Departure departure = this.departure(route, entity, process);
        if (departure == null) {
            entity.setPortalCooldown(0);
            return null;
        }

        Journeys<Entity> journeys = route.journeys();
        Journey journey = journeys.resume(entity, entity.getUUID(), departure);
        journey.isPreparation = false;
        if (journey.stage == Stage.REFUSED) {
            journeys.giveUp(entity);
            return null;
        }
        if (!journeys.confirm(journey)) {
            entity.setPortalCooldown(0);
            if (canStandStill(entity)) {
                // Some move before they look at the portal. From the next tick on they are held.
                process.setAsInsidePortalThisTick(true);
            }
            return null;
        }

        TeleportTransition transition = this.transition(route, journey, entity, process.getEntryPosition());
        journeys.depart(entity);
        return transition;
    }

    /** After the level's entities have ticked. */
    public void endTick() {
        this.end.endTick();
        this.gateways.endTick();
        if (this.route != null) {
            this.route.journeys().endTick();
        }
    }

    /** A player has a delay and a client that moves it. One that rides along must not stand still either. */
    private static boolean canStandStill(Entity entity) {
        return !(entity instanceof Player) && entity.countPlayerPassengers() == 0;
    }

    /** Null if the portals lead nowhere. */
    private @Nullable Route openRoute() {
        ServerLevel target = this.level.getServer()
                .getLevel(this.level.dimension() == Level.NETHER ? Level.OVERWORLD : Level.NETHER);
        if (target == null || !this.level.isAllowedToEnterPortal(target)) {
            return null;
        }

        if (this.route == null) {
            LiveArrivals arrivals = new LiveArrivals(target);
            this.route = new Route(arrivals, new Journeys<>(arrivals, this.server.turns(), () -> this.gate,
                    entity -> entity.isAlive() && entity.level() == this.level,
                    entity -> this.level.tickRateManager().isEntityFrozen(entity)));
        }
        return this.route;
    }

    /** Null if the portal isn't there any more. */
    private @Nullable Departure departure(Route route, Entity entity, PortalProcessor process) {
        BlockPos entry = process.getEntryPosition();
        BlockState state = this.level.getBlockState(entry);
        if (!state.is(Blocks.NETHER_PORTAL)) {
            return null;
        }

        Direction.Axis axis = state.getValue(NetherPortalBlock.AXIS);
        ServerLevel target = route.arrivals().level();
        double scale = DimensionType.getTeleportationScale(this.level.dimensionType(), target.dimensionType());
        BlockPos exit = target.getWorldBorder().clampToBounds(entity.getX() * scale, entity.getY(),
                entity.getZ() * scale);
        return new Departure(opening(this.level, entry, state, axis).minCorner, axis, exit, !entity.isSpectator());
    }

    /** Once the journey is confirmed: builds the portal if there is none, and lets vanilla find the place in it. */
    private TeleportTransition transition(Route route, Journey journey, Entity entity, BlockPos entry) {
        ServerLevel target = route.arrivals().level();
        BlockPos portal = journey.portal;
        if (portal != null) {
            BlockState state = target.getBlockState(portal);
            return PortalTravelInvoker.vanadium$transition(entity, entry,
                    opening(target, portal, state, state.getValue(BlockStateProperties.HORIZONTAL_AXIS)), target,
                    TeleportTransition.PLAY_PORTAL_SOUND.then(arrived -> arrived.placePortalTicket(portal)));
        }

        PortalSite site = Objects.requireNonNull(Objects.requireNonNull(journey.search, "no search").turn().site(),
                "no site");
        route.arrivals().build(site);
        route.journeys().portalBuilt();
        return PortalTravelInvoker.vanadium$transition(entity, entry,
                new BlockUtil.FoundRectangle(site.corner(), PortalSite.WIDTH, PortalSite.HEIGHT), target,
                TeleportTransition.PLAY_PORTAL_SOUND.then(TeleportTransition.PLACE_PORTAL_TICKET));
    }

    /** The whole opening around one of its blocks. */
    private static BlockUtil.FoundRectangle opening(ServerLevel level, BlockPos block, BlockState state,
                                                    Direction.Axis axis) {
        return BlockUtil.getLargestRectangleAround(block, axis, MAX_PORTAL_SIZE, Direction.Axis.Y, MAX_PORTAL_SIZE,
                pos -> level.getBlockState(pos) == state);
    }

    /** Lets go of all chunks on the other side. Who was about to leave stays. Calling it again does nothing. */
    @Override
    public void close() {
        this.closed = true;
        this.end.close();
        this.gateways.close();
        if (this.route != null) {
            this.route.journeys().close();
        }
    }
}
