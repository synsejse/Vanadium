package com.synsenetwork.vanadium.interest;

import net.minecraft.server.network.ServerPlayerConnection;
import org.jspecify.annotations.Nullable;

/** One entity in the {@link InterestIndex}, from when vanilla begins to track it until it stops. Server thread. */
public final class InterestMember {
    private final TrackedEntityAccess tracker;
    private final boolean shownToAll;

    /** With passengers and before the server's scaling, in blocks. */
    private int range;

    /** Both are null while it is in no index, which alone sets them. */
    private @Nullable InterestIndex index;
    private @Nullable InterestGroup group;

    private InterestMember(TrackedEntityAccess tracker, int range, boolean shownToAll) {
        this.tracker = tracker;
        this.range = range;
        this.shownToAll = shownToAll;
    }

    /** An entity that every player sees who is near enough and has its chunk. */
    public static InterestMember shownToAll(TrackedEntityAccess tracker, int range) {
        return new InterestMember(tracker, range, true);
    }

    /** An entity that chooses who sees it, and can change its mind without telling anybody. */
    public static InterestMember selective(TrackedEntityAccess tracker, int range) {
        return new InterestMember(tracker, range, false);
    }

    public TrackedEntityAccess tracker() {
        return this.tracker;
    }

    /** How far the entity is shown with its passengers, before the server's scaling. In blocks. */
    public int range() {
        return this.range;
    }

    /** After the passengers have changed. */
    void setRange(int range) {
        if (range == this.range) {
            return;
        }

        this.range = range;
        if (this.group != null) {
            this.group.forgetRanges();
        }
    }

    /** After the entity has moved to another section, and before anybody looks at it there. */
    public void moveTo(int chunkX, int chunkZ) {
        this.ownIndex().move(this, chunkX, chunkZ);
        this.tracker.vanadium$noteSectionChange();
    }

    /** After the client was added to those that have the entity. */
    public void noteSeen(ServerPlayerConnection viewer) {
        this.ownIndex().noteSeen(this, viewer);
    }

    /** After the client was removed from those that have the entity. */
    public void noteUnseen(ServerPlayerConnection viewer) {
        this.ownIndex().noteUnseen(this, viewer);
    }

    private InterestIndex ownIndex() {
        if (this.index == null) {
            throw new IllegalStateException("The entity is in no index");
        }
        return this.index;
    }

    boolean isShownToAll() {
        return this.shownToAll;
    }

    /** Whether vanilla still tracks the entity. */
    boolean isIndexed() {
        return this.index != null;
    }

    @Nullable InterestGroup group() {
        return this.group;
    }

    void enter(InterestIndex index, InterestGroup group) {
        this.index = index;
        this.group = group;
    }

    void leave() {
        this.index = null;
        this.group = null;
    }
}
