package com.synsenetwork.vanadium.tracking;

import com.synsenetwork.vanadium.session.SharedPacket;
import net.minecraft.network.protocol.game.ClientboundEntityPositionSyncPacket;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.PositionPath;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.Arrays;

/**
 * Tells the viewers of one entity where its turns have moved it, from {@link EntityMotion#begin} to
 * {@link EntityMotion#end}. It knows neither the entity nor the players, and never waits for the server thread or for a
 * client. Positions are absolute, so that a viewer can miss any of them.
 *
 * <p>It keeps every pose, but a mob's viewers are only offered one in the slots of its {@link MotionCadence}, or
 * earlier if it has gone far or somebody {@linkplain #expedite asks for it}. Whoever is written to gets the newest.
 */
public final class MotionPublisher {
    /** Vanilla's {@code ServerEntity.TOLERANCE_LEVEL_POSITION}, in blocks squared: shorter moves have to add up. */
    private static final double TOLERANCE_SQUARED = 7.6293945E-6F;

    /**
     * How far the viewers' pose may be behind before the next slot of the cadence, in blocks squared. At its usual
     * speed no mob with turns walks that far in the 2 slots between, which is vanilla's interval of 3 for all of them.
     * A thrown, falling or teleported one goes further.
     */
    private static final double MAX_LAG_SQUARED = 0.375 * 0.375;

    private final int entityId;

    /** Only the entity's turns use it. */
    private final MotionCadence cadence;

    /** Never changed, but replaced by the server thread. In the order of {@link EntityMotion}'s viewers. */
    private volatile Pairing[] pairings;

    /**
     * The newest pose, whether or not the viewers were offered it. Null before the first motion. Only turns write it,
     * and the first viewer's event loop encodes it for all.
     */
    private volatile @Nullable SharedPacket<ClientboundEntityPositionSyncPacket> latest;

    /** The slot up to which {@link #latest} holds. Written after it. */
    private volatile long latestSlot = Long.MIN_VALUE;

    /** What the viewers were offered last. Only turns use it. */
    private @Nullable SharedPacket<ClientboundEntityPositionSyncPacket> offered;

    /** Whether the next pose goes out without regard to the cadence. */
    private volatile boolean expedited;

    /** The live entity has at least this slot's pose, and so may a new viewer. Only the server thread uses it. */
    private long liveSlot = Long.MIN_VALUE;

    private volatile boolean retired;

    /** @param updateInterval the entity type's, in slots */
    MotionPublisher(int entityId, int updateInterval, int viewers) {
        this.entityId = entityId;
        this.cadence = new MotionCadence(entityId, updateInterval);
        Pairing[] created = new Pairing[viewers];
        for (int i = 0; i < viewers; i++) {
            created[i] = new Pairing(this, this.liveSlot);
        }
        this.pairings = created;
    }

    /**
     * Sends a pose that is committed, unless it looks the same as the last one, without regard to the cadence. Does
     * nothing once vanilla has the entity back. Any thread, one call at a time and in the order of the commits: the
     * entity's turn.
     *
     * @param yRot in degrees, as {@code xRot}
     */
    public void publish(Vec3 position, float yRot, float xRot, boolean onGround) {
        if (!this.retired) {
            this.keep(position, yRot, xRot, onGround);
            this.flush();
        }
    }

    /**
     * {@link #publish(Vec3, float, float, boolean)} at the entity type's update interval. The turn calls it in every
     * slot that it runs in, also if the entity stands still: this is how the viewers get the pose that it stopped in.
     *
     * @param slot the one that the pose belongs to
     */
    public void publish(long slot, Vec3 position, float yRot, float xRot, boolean onGround) {
        if (this.retired) {
            return;
        }
        this.keep(position, yRot, xRot, onGround);
        this.latestSlot = slot;

        boolean due = this.cadence.isDue(slot);
        if (this.expedited) {
            // Before the offers: a pairing that still can't use this pose asks again.
            this.expedited = false;
            // Also if nothing is new, because a viewer may be waiting for it.
            this.offerLatest();
        } else if (due || this.isFarBehind(position)) {
            this.flush();
        }
    }

    /** Has the next pose sent at once. Any thread. */
    public void expedite() {
        this.expedited = true;
    }

    /** Offers what the cadence has held back, for a turn that may have no successor for a while. As {@code publish}. */
    public void flush() {
        if (this.latest != this.offered) {
            this.offerLatest();
        }
    }

    private void keep(Vec3 position, float yRot, float xRot, boolean onGround) {
        SharedPacket<ClientboundEntityPositionSyncPacket> last = this.latest;
        if (last == null || !looksSame(last.packet(), position, yRot, xRot, onGround)) {
            this.latest = new SharedPacket<>(new ClientboundEntityPositionSyncPacket(this.entityId,
                    PositionPath.of(position), yRot, xRot, onGround));
        }
    }

    /** After {@link #latest} is written: a pairing that opens meanwhile finds it. */
    private void offerLatest() {
        this.offered = this.latest;
        for (Pairing pairing : this.pairings) {
            pairing.offer();
        }
    }

    private boolean isFarBehind(Vec3 position) {
        SharedPacket<ClientboundEntityPositionSyncPacket> offered = this.offered;
        return offered == null
                || offered.packet().position().endPosition().distanceToSqr(position) > MAX_LAG_SQUARED;
    }

    private static boolean looksSame(ClientboundEntityPositionSyncPacket last, Vec3 position, float yRot, float xRot,
            boolean onGround) {
        return last.onGround() == onGround
                && Mth.packDegrees(last.yRot()) == Mth.packDegrees(yRot)
                && Mth.packDegrees(last.xRot()) == Mth.packDegrees(xRot)
                && last.position().endPosition().distanceToSqr(position) < TOLERANCE_SQUARED;
    }

    int entityId() {
        return this.entityId;
    }

    @Nullable SharedPacket<ClientboundEntityPositionSyncPacket> latest() {
        return this.latest;
    }

    /**
     * Whether {@link #latest} is at least as new as this slot's pose. If not, the turn that publishes one is asked to
     * offer it. Any thread.
     */
    boolean hasPoseOf(long slot) {
        if (this.latestSlot >= slot) {
            return true;
        }
        this.expedite();
        // The turn may have looked just before that.
        return this.latestSlot >= slot;
    }

    boolean isRetired() {
        return this.retired;
    }

    /** The server thread, as all below. Nothing is written after what it sends from then on. */
    void retire() {
        this.retired = true;
    }

    /**
     * Notes that the live entity was given the pose of this slot. A client that gets the entity from now on may have
     * that pose already, and hears of no older one.
     */
    public void noteLivePose(long slot) {
        this.liveSlot = Math.max(this.liveSlot, slot);
    }

    Pairing pairing(int viewer) {
        return this.pairings[viewer];
    }

    /** Adds a pairing behind the others. */
    Pairing addPairing() {
        Pairing[] before = this.pairings;
        Pairing added = new Pairing(this, this.liveSlot);
        Pairing[] after = Arrays.copyOf(before, before.length + 1);
        after[before.length] = added;
        this.pairings = after;
        return added;
    }

    /** Ends a pairing; those behind it move up. */
    void removePairing(int viewer) {
        Pairing[] before = this.pairings;
        before[viewer].end();
        Pairing[] after = new Pairing[before.length - 1];
        System.arraycopy(before, 0, after, 0, viewer);
        System.arraycopy(before, viewer + 1, after, viewer, after.length - viewer);
        this.pairings = after;
    }
}
