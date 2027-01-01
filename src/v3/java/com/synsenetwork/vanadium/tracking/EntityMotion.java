package com.synsenetwork.vanadium.tracking;

import net.minecraft.server.network.ServerPlayerConnection;
import net.minecraft.world.entity.Entity;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * Tracks the viewers of one mob or boat. A {@link MotionPublisher} sends its poses while it has turns.
 * Vanilla decides who sees it and sends everything else, such as its metadata, head rotation and equipment.
 *
 * <p>The server thread's. Turns get nothing but the publisher.
 */
public final class EntityMotion {
    /** The entity type's, in ticks of vanilla's tracker, which are a publisher's slots. */
    private final int updateInterval;

    /** Those that vanilla has sent the entity to, in the order of the publisher's pairings. */
    private final List<ServerPlayerConnection> viewers = new ArrayList<>();

    /** The one that added the last viewer, or null before the first. An entity tracked again gets another. */
    private @Nullable ServerEntityAccess tracker;

    /** Null while vanilla sends the motion. */
    private @Nullable MotionPublisher publisher;

    /** For tests, which have no entity: one that is due in every slot. Others use {@link #of}. */
    public EntityMotion() {
        this(1);
    }

    /** As above, for an entity type with this interval. */
    public EntityMotion(int updateInterval) {
        this.updateInterval = updateInterval;
    }

    /** The entity's, which lasts as long as the entity. Mobs and boats have viewers in it. */
    public static EntityMotion of(Entity entity) {
        EntityMotionAccess access = (EntityMotionAccess) entity;
        EntityMotion motion = access.vanadium$motion();
        if (motion == null) {
            motion = new EntityMotion(entity.getType().updateInterval());
            access.vanadium$setMotion(motion);
        }
        return motion;
    }

    /**
     * Takes the motion over from vanilla, whose relative moves end with this call. Viewers hear of the entity again
     * with the first pose that is published.
     *
     * @param entityId the entity's network id
     */
    public MotionPublisher begin(int entityId) {
        if (this.publisher != null) {
            throw new IllegalStateException("Entity " + entityId + " already has a publisher");
        }

        MotionPublisher begun = new MotionPublisher(entityId, this.updateInterval, this.viewers.size());
        this.publisher = begun;
        for (int i = 0; i < this.viewers.size(); i++) {
            this.viewers.get(i).send(new Pairing.Opening(begun.pairing(i)));
        }
        return begun;
    }

    /**
     * Gives the motion back to vanilla. Viewers may have seen different poses. They all get the live position that
     * vanilla uses as the base for its relative moves.
     */
    public void end() {
        MotionPublisher ended = this.publisher;
        if (ended == null) {
            throw new IllegalStateException("The entity has no publisher");
        }

        this.publisher = null;
        ended.retire();
        if (this.tracker != null) {
            this.tracker.vanadium$resync();
        }
    }

    /** Whether vanilla must not send where the entity is. */
    public boolean isPublished() {
        return this.publisher != null;
    }

    /** After vanilla has sent the entity to somebody. */
    public void addViewer(ServerPlayerConnection viewer, ServerEntityAccess tracker) {
        this.tracker = tracker;
        this.viewers.add(viewer);
        if (this.publisher != null) {
            viewer.send(new Pairing.Opening(this.publisher.addPairing()));
        }
    }

    /** Before vanilla has somebody remove the entity. */
    public void removeViewer(ServerPlayerConnection viewer) {
        int index = this.viewers.indexOf(viewer);
        if (index < 0) {
            return;
        }

        this.viewers.remove(index);
        if (this.publisher != null) {
            this.publisher.removePairing(index);
        }
    }
}
