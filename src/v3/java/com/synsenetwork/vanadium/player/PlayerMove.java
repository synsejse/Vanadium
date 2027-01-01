package com.synsenetwork.vanadium.player;

import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

/**
 * One move as a player sent it, and what a turn makes of it. The packet carries it to the server thread, so the two
 * can't be mistaken for those of another packet, and both go together.
 */
public final class PlayerMove {
    /** Vanilla clamps what players ask for to this, in blocks. */
    private static final double MAX_HORIZONTAL = 3.0E7;
    private static final double MAX_VERTICAL = 2.0E7;

    private final long sequence;
    private final @Nullable Vec3 position;

    /** From the turn to the server thread; null until there is one, which may be never. */
    private volatile @Nullable SolvedMove answer;

    /** The turn's: the base from which nothing is left to work out. */
    @Nullable MoveBase settledFor;

    /**
     * @param sequence counts all moves of a session, whether or not they have a position
     * @param position where the player wants to be, or null for a move that leaves that as it is
     */
    PlayerMove(long sequence, @Nullable Vec3 position) {
        this.sequence = sequence;
        this.position = position;
    }

    /** Any thread. Vanilla disconnects players who send NaN, so that is no position here. */
    static PlayerMove of(long sequence, ServerboundMovePlayerPacket packet) {
        double x = packet.getX(0.0);
        double y = packet.getY(0.0);
        double z = packet.getZ(0.0);
        if (!packet.hasPosition() || Double.isNaN(x) || Double.isNaN(y) || Double.isNaN(z)) {
            return new PlayerMove(sequence, null);
        }
        return new PlayerMove(sequence, new Vec3(Mth.clamp(x, -MAX_HORIZONTAL, MAX_HORIZONTAL),
                Mth.clamp(y, -MAX_VERTICAL, MAX_VERTICAL), Mth.clamp(z, -MAX_HORIZONTAL, MAX_HORIZONTAL)));
    }

    /** Whether a move could lead there. Commands can put a player further away. */
    static boolean canReach(Vec3 position) {
        return Math.abs(position.x) <= MAX_HORIZONTAL && Math.abs(position.y) <= MAX_VERTICAL
                && Math.abs(position.z) <= MAX_HORIZONTAL;
    }

    long sequence() {
        return this.sequence;
    }

    @Nullable Vec3 position() {
        return this.position;
    }

    @Nullable SolvedMove answer() {
        return this.answer;
    }

    void setAnswer(@Nullable SolvedMove answer) {
        this.answer = answer;
    }
}
