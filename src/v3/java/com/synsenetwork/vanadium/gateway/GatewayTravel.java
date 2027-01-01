package com.synsenetwork.vanadium.gateway;

import com.synsenetwork.vanadium.mixin.world.level.block.entity.TheEndGatewayAccessor;
import com.synsenetwork.vanadium.travel.ChunkLoad;
import com.synsenetwork.vanadium.travel.EndProgress;
import com.synsenetwork.vanadium.travel.HeldJourneys;
import com.synsenetwork.vanadium.travel.SharedLoads;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.PortalProcessor;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.TheEndGatewayBlockEntity;
import net.minecraft.world.level.portal.TeleportTransition;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import java.util.Objects;

/**
 * Travel through the End gateways of one level. Vanilla loads the chunks around the exit in the tick in which somebody
 * enters, and up to 17 more the first time, to find a place for the exit. Here the traveller stands still meanwhile, as
 * in an End portal, and everybody else goes on. All who wait in one gateway share a {@link GatewayPassage}, so it gets
 * one exit. Minecraft then looks for the place beside the exit and teleports the traveller, with whoever rides it.
 *
 * <p>The traveller and the gateway stay in the saves of the level, and nothing of a journey does.
 * {@link com.synsenetwork.vanadium.travel.PortalTravel} owns it. Server thread.
 */
public final class GatewayTravel implements AutoCloseable {
    private static final Logger LOGGER = LogManager.getLogger("Vanadium");

    /** Between a failure and the next try, for everybody in the same gateway. Chosen, not measured. */
    private static final int RETRY_TICKS = 300;

    private static final Component FAILURE = Component.literal("The server can't load the other side of this End "
            + "gateway. You can move again. If it still doesn't work later, please tell an admin.");

    private final ServerLevel level;
    private final SharedLoads<BlockPos> passages;
    private final HeldJourneys journeys;

    /** Gateways whose other side could not be prepared, with the tick from which they can be used again. */
    private final Object2IntOpenHashMap<BlockPos> retryTicks = new Object2IntOpenHashMap<>();
    private int tick;

    public GatewayTravel(ServerLevel level) {
        this.level = level;
        this.passages = new SharedLoads<>(pos -> new GatewayPassage(new LiveGatewayHost(level, pos)));
        this.journeys = new HeldJourneys(level, traveller -> this.passages.share(() -> entry(traveller)), this::fail);
    }

    private static BlockPos entry(Entity traveller) {
        return Objects.requireNonNull(traveller.portalProcess, "the traveller isn't in a gateway").getEntryPosition();
    }

    public EndProgress progress() {
        return this.journeys.progress();
    }

    /** In place of the tick of an entity and its passengers. True if it must not tick, because it has to wait. */
    public boolean hold(Entity entity, PortalProcessor process) {
        if (!process.isInsidePortalThisTick() || !entity.canUsePortal(false)
                || !this.canLeave(process.getEntryPosition())) {
            this.journeys.drop(entity);
            return false;
        }
        return this.journeys.hold(entity, process);
    }

    /** Whether the gateway is there and leads somewhere, or can get an exit, which it only does in the End. */
    private boolean canLeave(BlockPos entry) {
        if (this.retryTicks.containsKey(entry) || !this.level.isAllowedToEnterPortal(this.level)) {
            return false;
        }
        TheEndGatewayBlockEntity gateway = new LiveGatewayHost(this.level, entry).gateway();
        return gateway != null && (this.level.dimension() == Level.END
                || ((TheEndGatewayAccessor) gateway).vanadium$exit() != null);
    }

    /**
     * In place of vanilla's search for the other side.
     *
     * @return null if the entity has to stay, for now or because the gateway leads nowhere
     */
    public @Nullable TeleportTransition depart(Entity entity, PortalProcessor process) {
        BlockPos entry = process.getEntryPosition();
        if (!this.canLeave(entry)) {
            this.journeys.drop(entity);
            if (this.retryTicks.containsKey(entry) || new LiveGatewayHost(this.level, entry).gateway() == null) {
                // Standing in the restored gateway would renew the cooldown of a trip that never happened.
                entity.setPortalCooldown(0);
            }
            return null;
        }
        if (this.journeys.arrival(entity, process) == null) {
            return null;
        }

        TeleportTransition transition = process.getPortalDestination(this.level, entity);
        this.journeys.depart(entity);
        return transition;
    }

    /** False as soon as somebody has moved it. */
    public boolean isHeld(Entity entity) {
        return this.journeys.isHeld(entity);
    }

    /** From the next tick on all who wait in this gateway are free, and can walk or fall out of it. */
    private void fail(Entity traveller, ChunkLoad arrival, @Nullable RuntimeException cause) {
        BlockPos entry = entry(traveller);
        this.retryTicks.put(entry, this.tick + RETRY_TICKS);
        LOGGER.error("{} can't leave through the End gateway at {} in {}: the other side can't be prepared. Nobody can "
                        + "use this gateway for {} ticks", traveller.getPlainTextName(), entry.toShortString(),
                this.level.dimension().identifier(), RETRY_TICKS, cause);

        for (Entity member : traveller.getSelfAndPassengers().toList()) {
            if (member instanceof ServerPlayer player) {
                player.sendSystemMessage(FAILURE);
            }
        }
    }

    /** After the level's entities have ticked. */
    public void endTick() {
        this.journeys.endTick();
        this.tick++;
        if (!this.retryTicks.isEmpty()) {
            this.retryTicks.object2IntEntrySet().removeIf(entry -> this.tick - entry.getIntValue() >= 0);
        }
    }

    /** Lets go of all chunks on the other side. Who was about to leave stays. Calling it again does nothing. */
    @Override
    public void close() {
        this.journeys.close();
    }
}
