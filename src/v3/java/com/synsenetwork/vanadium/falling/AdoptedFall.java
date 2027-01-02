package com.synsenetwork.vanadium.falling;

import com.synsenetwork.vanadium.turn.TurnHandle;
import net.minecraft.world.entity.item.FallingBlockEntity;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

/**
 * A vanilla falling block that has turns of its own, and what the server thread has made of them: the vanilla entity
 * follows the published one, and whatever differs from what it was given comes from somebody else. All of it is the
 * server thread's, except {@link #state}.
 */
final class AdoptedFall {
    final FallingBlockEntity block;
    final FallTurn turn;
    final TurnHandle handle;

    /** The game time of the vanilla entity's last tick. */
    long lastTick;

    /** What the vanilla entity was given last. */
    private Vec3 position;
    private Vec3 velocity;
    private int time;

    AdoptedFall(FallingBlockEntity block, FallTurn turn, TurnHandle handle, long lastTick) {
        this.block = block;
        this.turn = turn;
        this.handle = handle;
        this.lastTick = lastTick;
        this.noteGiven();
    }

    /** The published state, or null if the block has gone back to vanilla. Any thread. */
    @Nullable FallState state() {
        return this.turn.state();
    }

    /** After the vanilla entity was given another state. */
    void noteGiven() {
        this.position = this.block.position();
        this.velocity = this.block.getDeltaMovement();
        this.time = this.block.time;
    }

    /** Whether the vanilla entity already has this published state. */
    boolean has(FallState state) {
        return state.time() == this.time;
    }

    /** Whether somebody has moved or pushed the vanilla entity or set its time, such as a piston or a command. */
    boolean wasChanged() {
        return !this.block.position().equals(this.position) || !this.block.getDeltaMovement().equals(this.velocity)
                || this.block.time != this.time;
    }
}
