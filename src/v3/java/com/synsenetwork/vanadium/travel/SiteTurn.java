package com.synsenetwork.vanadium.travel;

import com.synsenetwork.vanadium.turn.Turn;
import com.synsenetwork.vanadium.turn.TurnHandle;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import org.jspecify.annotations.Nullable;

import java.util.UUID;

/**
 * Owns the single turn that looks for the place of one traveller's new portal, on any worker. It has a copy of the
 * terrain and changes nothing. It has no clock, so it also runs while the game is frozen.
 */
final class SiteTurn implements Turn {
    private final UUID traveller;
    private final SiteTerrain terrain;
    private final BlockPos exit;
    private final Direction.Axis axis;
    private final TravelGate gate;

    /** Null if there is no place. Written before {@link #done}, and by nobody after that. */
    private @Nullable PortalSite site;
    private volatile boolean done;

    SiteTurn(UUID traveller, SiteTerrain terrain, Departure departure, TravelGate gate) {
        this.traveller = traveller;
        this.terrain = terrain;
        this.exit = departure.exit();
        this.axis = departure.axis();
        this.gate = gate;
    }

    @Override
    public void run(TurnHandle handle, int worker) {
        this.site = SiteSearch.find(this.terrain, this.exit, this.axis);
        this.gate.searched(this.traveller);
        this.done = true;
        handle.retire();
    }

    SiteTerrain terrain() {
        return this.terrain;
    }

    /** Any thread. */
    boolean isDone() {
        return this.done;
    }

    /** Any thread, once it {@link #isDone}. Null if there is no place. */
    @Nullable PortalSite site() {
        return this.site;
    }

    /** For the watchdog and crash reports. */
    @Override
    public String toString() {
        return "the search of " + this.traveller + " for a portal's place near " + this.exit.toShortString();
    }
}
