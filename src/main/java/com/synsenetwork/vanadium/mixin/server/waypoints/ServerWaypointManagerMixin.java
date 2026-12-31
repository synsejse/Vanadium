package com.synsenetwork.vanadium.mixin.server.waypoints;

import com.synsenetwork.vanadium.tracking.LocatorBar;
import com.synsenetwork.vanadium.tracking.LocatorBarAccess;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.waypoints.ServerWaypointManager;
import net.minecraft.world.waypoints.WaypointTransmitter;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Unique;

import java.util.Set;

/**
 * {@link LocatorBar} replaces the table of connections. It finds out by itself, once per tick, who moved and whether
 * the bar is on, so that only transmitters that start and stop are left to report here.
 */
@Mixin(ServerWaypointManager.class)
public abstract class ServerWaypointManagerMixin implements LocatorBarAccess {
    @Unique
    private final LocatorBar vanadium$locatorBar = new LocatorBar();

    @Override
    public LocatorBar vanadium$locatorBar() {
        return this.vanadium$locatorBar;
    }

    /**
     * @author Vanadium
     * @reason Replaced by {@link LocatorBar}.
     */
    @Overwrite
    public void trackWaypoint(WaypointTransmitter waypoint) {
        this.vanadium$locatorBar.track(waypoint);
    }

    /**
     * @author Vanadium
     * @reason Replaced by {@link LocatorBar}.
     */
    @Overwrite
    public void updateWaypoint(WaypointTransmitter waypoint) {
    }

    /**
     * @author Vanadium
     * @reason Replaced by {@link LocatorBar}.
     */
    @Overwrite
    public void untrackWaypoint(WaypointTransmitter waypoint) {
        this.vanadium$locatorBar.untrack(waypoint);
    }

    /**
     * @author Vanadium
     * @reason Replaced by {@link LocatorBar}; every player of the level receives.
     */
    @Overwrite
    public void addPlayer(ServerPlayer player) {
        if (player.isTransmittingWaypoint()) {
            this.vanadium$locatorBar.track(player);
        }
    }

    /**
     * @author Vanadium
     * @reason Replaced by {@link LocatorBar}.
     */
    @Overwrite
    public void updatePlayer(ServerPlayer player) {
    }

    /**
     * @author Vanadium
     * @reason Replaced by {@link LocatorBar}.
     */
    @Overwrite
    public void removePlayer(ServerPlayer player) {
        this.vanadium$locatorBar.untrack(player);
    }

    /**
     * @author Vanadium
     * @reason Replaced by {@link LocatorBar}.
     */
    @Overwrite
    public void breakAllConnections() {
    }

    /**
     * @author Vanadium
     * @reason Replaced by {@link LocatorBar}; vanilla also asks levels the entity is not in.
     */
    @Overwrite
    public void remakeConnections(WaypointTransmitter waypoint) {
        if (this.vanadium$locatorBar.getTransmitters().contains(waypoint)) {
            this.vanadium$locatorBar.track(waypoint);
        }
    }

    /**
     * @author Vanadium
     * @reason Replaced by {@link LocatorBar}.
     */
    @Overwrite
    public Set<WaypointTransmitter> transmitters() {
        return this.vanadium$locatorBar.getTransmitters();
    }
}
