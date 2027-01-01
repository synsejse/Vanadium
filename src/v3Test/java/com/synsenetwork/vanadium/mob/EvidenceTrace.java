package com.synsenetwork.vanadium.mob;

import com.synsenetwork.vanadium.world.WorldSimulation;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Shows whether the server thread can go by what a mob's turn has found out about the blocks around it, and holds the
 * mob's next turn, so that no later one can find out anything else. The gate runs on the workers. Everything else is
 * the server thread's.
 */
public final class EvidenceTrace implements TurnGate {
    /** After it the held turn fails, and with it the server. */
    private static final long MAX_HOLD_SECONDS = 60;

    /** One turn that is held, or will be. */
    private record Hold(CountDownLatch entered, CountDownLatch released) {
        private Hold() {
            this(new CountDownLatch(1), new CountDownLatch(1));
        }
    }

    private final WorldSimulation simulation;
    private final Mob mob;
    private final UUID id;

    /** Null if no turn is to be held. Written by the server thread, read by workers. */
    private volatile @Nullable Hold hold;

    public EvidenceTrace(WorldSimulation simulation, Mob mob) {
        this.simulation = simulation;
        this.mob = mob;
        this.id = mob.getUUID();
    }

    public void install() {
        this.simulation.mobs().setGate(this);
    }

    /** Whether the mob has turns, and the evidence of the one that it follows holds where it is now. */
    public boolean isProven() {
        AdoptedMob known = this.simulation.mobs().adopted(this.mob);
        return known != null && this.simulation.mobs().isProven(known);
    }

    /** Holds the mob's next turn before it publishes anything. */
    public void hold() {
        check(this.hold == null, "a turn is held already");
        this.hold = new Hold();
    }

    /** Whether the turn has come, and has not been released. */
    public boolean isHeld() {
        Hold current = this.hold;
        return current != null && current.entered.getCount() == 0;
    }

    /** Lets the held turn go on. Does nothing if there is none. */
    public void release() {
        Hold current = this.hold;
        this.hold = null;
        if (current != null) {
            current.released.countDown();
        }
    }

    @Override
    public void drafted(UUID mob, Vec3 published, Vec3 planned) {
        Hold current = this.hold;
        // If vanilla gets the mob meanwhile and gives it back, that is another owner, whose turns go on.
        if (current == null || !mob.equals(this.id) || current.entered.getCount() == 0) {
            return;
        }

        current.entered.countDown();
        try {
            check(current.released.await(MAX_HOLD_SECONDS, TimeUnit.SECONDS), "the held turn was not released");
        } catch (InterruptedException e) {
            throw new AssertionError("the held turn was interrupted", e);
        }
    }
}
