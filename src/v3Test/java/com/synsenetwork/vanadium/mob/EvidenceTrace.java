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

    /** The hold that a turn of a later owner has passed, or null. Written by workers. */
    private volatile @Nullable Hold passed;

    /** How many turns were to be held so far. */
    private int holds;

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
        this.holds++;
    }

    /** How many times {@link #hold} was called. */
    public int holds() {
        return this.holds;
    }

    /** Whether a turn is held or will be. */
    public boolean isHolding() {
        return this.hold != null;
    }

    /** Whether the turn has come and has not been released, and no later owner's turn has passed it. */
    public boolean isHeld() {
        Hold current = this.hold;
        return current != null && current.entered.getCount() == 0 && this.passed != current;
    }

    /**
     * Whether the turn has come, but the evidence before it is of no use any more. Only a release brings another. Not
     * while the vanilla mob has yet to get the pose that was published last: its evidence can still hold.
     */
    public boolean hasLostProof() {
        Hold current = this.hold;
        if (current == null || current.entered.getCount() != 0) {
            return false;
        }

        AdoptedMob known = this.simulation.mobs().adopted(this.mob);
        MobBody body = known == null ? null : known.body();
        if (body == null || this.passed == current) {
            return true;
        }
        return known.evidence == body.evidence() && !this.simulation.mobs().isProven(known);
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
        if (current == null || !mob.equals(this.id)) {
            return;
        }
        if (current.entered.getCount() == 0) {
            // Vanilla got the mob meanwhile and gave it back: that is another owner, whose turns go on.
            this.passed = current;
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
