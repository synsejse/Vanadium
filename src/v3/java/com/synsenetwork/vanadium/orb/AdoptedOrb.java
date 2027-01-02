package com.synsenetwork.vanadium.orb;

import com.synsenetwork.vanadium.turn.TurnHandle;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

/**
 * A vanilla orb that has turns of its own, and what the server thread has made of them: the vanilla orb follows the
 * published one, and whatever differs from what it was given comes from somebody else. All of it is the server
 * thread's, except {@link #state}.
 */
final class AdoptedOrb {
    final ExperienceOrb orb;
    final OrbTurn turn;
    final TurnHandle handle;

    /** The {@link OrbState#landings} of what the vanilla orb was given last. */
    int landings;

    /** The game time of the vanilla orb's last tick. */
    long lastTick;

    /** What the vanilla orb was given last. */
    private Vec3 position;
    private Vec3 velocity;
    private int age;

    AdoptedOrb(ExperienceOrb orb, OrbTurn turn, TurnHandle handle, long lastTick) {
        this.orb = orb;
        this.turn = turn;
        this.handle = handle;
        this.lastTick = lastTick;
        this.noteGiven();
    }

    /** The published state, or null if the orb has gone back to vanilla. Any thread. */
    @Nullable OrbState state() {
        return this.turn.state();
    }

    /** After the vanilla orb was given another state. */
    void noteGiven() {
        this.position = this.orb.position();
        this.velocity = this.orb.getDeltaMovement();
        this.age = ((OrbAccess) this.orb).vanadium$age();
    }

    /** Whether the vanilla orb already has this published state. */
    boolean has(OrbState state) {
        return state.age() == this.age;
    }

    /** Whether somebody has moved or pushed the vanilla orb or set its age, as a merge with a younger one does. */
    boolean wasChanged() {
        return !this.orb.position().equals(this.position) || !this.orb.getDeltaMovement().equals(this.velocity)
                || ((OrbAccess) this.orb).vanadium$age() != this.age;
    }
}
