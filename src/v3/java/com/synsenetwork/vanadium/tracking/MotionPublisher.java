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
 */
public final class MotionPublisher {
    /** Vanilla's {@code ServerEntity.TOLERANCE_LEVEL_POSITION}, in blocks squared: shorter moves have to add up. */
    private static final double TOLERANCE_SQUARED = 7.6293945E-6F;

    private final int entityId;

    /** Never changed, but replaced by the server thread. In the order of {@link EntityMotion}'s viewers. */
    private volatile Pairing[] pairings;

    /** Null before the first motion. Only turns write it, and the first viewer's event loop encodes it for all. */
    private volatile @Nullable SharedPacket<ClientboundEntityPositionSyncPacket> latest;

    private volatile boolean retired;

    MotionPublisher(int entityId, int viewers) {
        this.entityId = entityId;
        Pairing[] created = new Pairing[viewers];
        for (int i = 0; i < viewers; i++) {
            created[i] = new Pairing(this);
        }
        this.pairings = created;
    }

    /**
     * Sends a pose that is committed, unless it looks the same as the last one. Does nothing once vanilla has the
     * entity back. Any thread, one call at a time and in the order of the commits: the entity's turn.
     *
     * @param yRot in degrees, as {@code xRot}
     */
    public void publish(Vec3 position, float yRot, float xRot, boolean onGround) {
        SharedPacket<ClientboundEntityPositionSyncPacket> last = this.latest;
        if (this.retired || last != null && looksSame(last.packet(), position, yRot, xRot, onGround)) {
            return;
        }

        // Before the look at the pairings: one that opens meanwhile finds it.
        this.latest = new SharedPacket<>(new ClientboundEntityPositionSyncPacket(this.entityId,
                PositionPath.of(position), yRot, xRot, onGround));
        for (Pairing pairing : this.pairings) {
            pairing.offer();
        }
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

    boolean isRetired() {
        return this.retired;
    }

    /** The server thread, as all below. Nothing is written after what it sends from then on. */
    void retire() {
        this.retired = true;
    }

    Pairing pairing(int viewer) {
        return this.pairings[viewer];
    }

    /** Adds a pairing behind the others. */
    Pairing addPairing() {
        Pairing[] before = this.pairings;
        Pairing added = new Pairing(this);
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
