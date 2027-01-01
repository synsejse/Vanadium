package com.synsenetwork.vanadium.travel;

import com.synsenetwork.vanadium.turn.TurnHandle;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/**
 * One traveller's way to the other side of a portal, as far as it is prepared. The traveller stays in the world and in
 * its saves meanwhile, and a save knows nothing of this. {@link Journeys} owns it. Server thread.
 */
final class Journey implements AutoCloseable {
    enum Stage {
        /** Others have to end first. It holds nothing. */
        QUEUED,
        /** The chunks load that may have a portal. */
        LOOKING,
        /** The surroundings load of the portal or, without one, of the exit. */
        APPROACHING,
        /** The surroundings of the exit are copied. */
        CAPTURING,
        /** A turn looks for the place of a new portal, or has to get room in the pool first. */
        SEARCHING,
        /** The traveller can go, if {@link Journeys#confirm} still says so then. */
        READY,
        /** The traveller can't go. */
        REFUSED
    }

    /** @param handle null while the pool is full */
    record Search(SiteTurn turn, @Nullable TurnHandle handle) {
    }

    final UUID traveller;
    final Departure departure;

    Stage stage = Stage.QUEUED;

    /** Whether the traveller's time in the portal isn't over yet. Until then another step changes the exit. */
    boolean isPreparation;

    /** Where the traveller stands still meanwhile, or null if it doesn't. */
    @Nullable Vec3 heldAt;

    /** The {@link Journeys}' tick in which the traveller was last in the portal. */
    int lastTick;

    @Nullable ChunkLoad reach;
    @Nullable ChunkLoad surroundings;

    /** A block of the portal that it leads to, or null if there is none. */
    @Nullable BlockPos portal;

    /** Blocks that turned out to be no portal. */
    final Set<BlockPos> noPortals = new HashSet<>();

    /** How many portals the {@link Journeys} had built when this one looked for one. */
    long knownPortals;

    /** There while {@link Stage#CAPTURING}. */
    @Nullable SiteCapture capture;

    /** There from {@link Stage#SEARCHING} on, unless there is a {@link #portal}. */
    @Nullable Search search;

    Journey(UUID traveller, Departure departure) {
        this.traveller = traveller;
        this.departure = departure;
    }

    /**
     * Whether who leaves from there can go on with this one. After the delay another exit doesn't matter: it changes
     * with each step within the portal, and with a border that moves. {@link Journeys#resume} sees to it that the old
     * one can still be used.
     */
    boolean beginsAt(Departure other) {
        if (this.isPreparation) {
            return this.departure.equals(other);
        }
        return this.departure.corner().equals(other.corner()) && this.departure.axis() == other.axis()
                && this.departure.mayBuild() == other.mayBuild();
    }

    /** Forgets the place of a new portal. A turn that runs goes on, but nobody looks at its result. */
    void endSearch() {
        if (this.search != null && this.search.handle() != null) {
            this.search.handle().retire();
        }
        this.search = null;
        this.capture = null;
    }

    /** Lets go of everything. Calling it again does nothing. */
    @Override
    public void close() {
        this.endSearch();
        if (this.reach != null) {
            this.reach.close();
        }
        if (this.surroundings != null) {
            this.surroundings.close();
        }
    }
}
