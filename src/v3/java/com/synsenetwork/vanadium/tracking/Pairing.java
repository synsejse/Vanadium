package com.synsenetwork.vanadium.tracking;

import com.synsenetwork.vanadium.session.PacketGroup;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundEntityPositionSyncPacket;
import org.jspecify.annotations.Nullable;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * One viewer of an entity while one {@link MotionPublisher} moves it. It is the identity that a write is checked
 * against: network ids, connections and bodies can come back, a pairing never does.
 *
 * <p>It is also the marker for its motion, and has at most one place in the stream however often the entity moves. What
 * is written there is the newest motion by then, so a slow client skips the older ones.
 */
final class Pairing implements StreamMarker {
    /** Follows the packets that add the entity to the client, from where on the client can be told of its motion. */
    record Opening(Pairing pairing) implements StreamMarker {
        @Override
        public @Nullable Packet<?> atWrite(ObserverSession session) {
            return this.pairing.open(session);
        }
    }

    private final MotionPublisher publisher;
    private final PacketGroup group = PacketGroup.ofSmall(this);

    /** Its motion has a place in the stream, or waits for one. */
    private final AtomicBoolean queued = new AtomicBoolean();

    /** Null until the client has the entity. Set by the event loop. */
    private volatile @Nullable ObserverSession session;

    /** Set by the server thread before it has the client remove the entity. */
    private volatile boolean ended;

    /** Only the event loop uses these: the session's {@link ObserverSession#world}, and what was written last. */
    private int world;
    private @Nullable ClientboundEntityPositionSyncPacket written;

    Pairing(MotionPublisher publisher) {
        this.publisher = publisher;
    }

    PacketGroup group() {
        return this.group;
    }

    /** The server thread, before it sends the removal: a write that began earlier is ahead of that in the stream. */
    void end() {
        this.ended = true;
    }

    /** Whether nothing will be written for it any more. Any thread. */
    boolean isOver() {
        return this.ended || this.publisher.isRetired();
    }

    /** After the publisher has new motion. Any thread. */
    void offer() {
        ObserverSession session = this.session;
        // One that isn't open yet looks for motion when it is.
        if (session != null && !this.isOver() && this.queued.compareAndSet(false, true)) {
            session.append(this);
        }
    }

    private @Nullable Packet<?> open(ObserverSession session) {
        this.world = session.world();
        this.session = session;
        return this.newMotion(session);
    }

    @Override
    public @Nullable Packet<?> atWrite(ObserverSession session) {
        // Before the look at the motion: what is published after it gets a place of its own.
        this.queued.set(false);
        return this.newMotion(session);
    }

    private @Nullable Packet<?> newMotion(ObserverSession session) {
        if (this.isOver() || session != this.session || session.world() != this.world) {
            return null;
        }

        ClientboundEntityPositionSyncPacket latest = this.publisher.latest();
        if (latest == this.written) {
            return null;
        }
        this.written = latest;
        return latest;
    }

    @Override
    public String toString() {
        return "motion of entity " + this.publisher.entityId();
    }
}
