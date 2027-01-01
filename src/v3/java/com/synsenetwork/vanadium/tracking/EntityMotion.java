package com.synsenetwork.vanadium.tracking;

import net.minecraft.server.network.ServerPlayerConnection;
import net.minecraft.world.entity.Entity;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * Who sees a mob, and who tells them where it is: vanilla, or a {@link MotionPublisher} while the mob has turns of its
 * own. Vanilla goes on deciding who sees it and sending everything else, such as its metadata, head and equipment.
 *
 * <p>The server thread's. Turns get nothing but the publisher.
 */
public final class EntityMotion {
    /** Those that vanilla has sent the mob to, in the order of the publisher's pairings. */
    private final List<ServerPlayerConnection> viewers = new ArrayList<>();

    /** The one that added the last viewer, or null before the first. A mob that is tracked again gets another. */
    private @Nullable ServerEntityAccess tracker;

    /** Null while vanilla sends the motion. */
    private @Nullable MotionPublisher publisher;

    /** For tests, which have no entity. Others use {@link #of}. */
    public EntityMotion() {
    }

    /** The entity's, which lasts as long as the entity. Only mobs have viewers in it. */
    public static EntityMotion of(Entity entity) {
        EntityMotionAccess access = (EntityMotionAccess) entity;
        EntityMotion motion = access.vanadium$motion();
        if (motion == null) {
            motion = new EntityMotion();
            access.vanadium$setMotion(motion);
        }
        return motion;
    }

    /**
     * Takes the motion over from vanilla, whose relative moves end with this call. The viewers hear of the mob again
     * with the first pose that is published.
     *
     * @param entityId the mob's network id
     */
    public MotionPublisher begin(int entityId) {
        if (this.publisher != null) {
            throw new IllegalStateException("Entity " + entityId + " already has a publisher");
        }

        MotionPublisher begun = new MotionPublisher(entityId, this.viewers.size());
        this.publisher = begun;
        for (int i = 0; i < this.viewers.size(); i++) {
            this.viewers.get(i).send(new Pairing.Opening(begun.pairing(i)));
        }
        return begun;
    }

    /**
     * Gives the motion back to vanilla. The viewers get the live mob's position as it is, which has to be the one that
     * vanilla goes on from. They may have seen different poses last, and vanilla's relative moves need a common one.
     */
    public void end() {
        MotionPublisher ended = this.publisher;
        if (ended == null) {
            throw new IllegalStateException("The mob has no publisher");
        }

        this.publisher = null;
        ended.retire();
        if (this.tracker != null) {
            this.tracker.vanadium$resync();
        }
    }

    /** Whether vanilla must not send where the mob is. */
    public boolean isPublished() {
        return this.publisher != null;
    }

    /** After vanilla has sent the mob to somebody. */
    public void addViewer(ServerPlayerConnection viewer, ServerEntityAccess tracker) {
        this.tracker = tracker;
        this.viewers.add(viewer);
        if (this.publisher != null) {
            viewer.send(new Pairing.Opening(this.publisher.addPairing()));
        }
    }

    /** Before vanilla has somebody remove the mob. */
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
