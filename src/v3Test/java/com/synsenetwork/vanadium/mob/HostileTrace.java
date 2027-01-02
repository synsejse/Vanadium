package com.synsenetwork.vanadium.mob;

import com.synsenetwork.vanadium.world.WorldSimulation;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.monster.skeleton.Skeleton;
import net.minecraft.world.phys.Vec3;

import java.util.Objects;

/** Shows what the turns of a level's hostile mobs have published. Changes nothing. Server thread. */
public final class HostileTrace {
    private final WorldSimulation simulation;

    public HostileTrace(WorldSimulation simulation) {
        this.simulation = simulation;
    }

    /** Whether the mob has turns of its own. */
    public boolean isAdopted(Mob mob) {
        return this.simulation.mobs().adopted(mob) != null;
    }

    /** The network ID of whom the mob's turns hunt, 0 for nobody. */
    public int prey(Mob mob) {
        return this.body(mob).intent().hunt().prey();
    }

    /** Where the published mob is. */
    public Vec3 position(Mob mob) {
        return this.body(mob).pose().position();
    }

    /** Whether the published skeleton draws its bow. */
    public boolean isDrawing(Skeleton skeleton) {
        return this.aim(skeleton).isDrawing();
    }

    /** Whether a turn has asked for a shot that the server thread hasn't looked at yet. */
    public boolean hasOpenShot(Skeleton skeleton) {
        return this.askedShot(skeleton) > this.judgedShot(skeleton);
    }

    /** The slot of the last turn that has asked for a shot at the prey. */
    public long askedShot(Skeleton skeleton) {
        return this.aim(skeleton).shotSlot();
    }

    /** The slot of the last shot that the server thread has looked at, whether or not there was an arrow. */
    public long judgedShot(Skeleton skeleton) {
        return this.known(skeleton).attackTurn;
    }

    private BowAim aim(Skeleton skeleton) {
        return Objects.requireNonNull(this.body(skeleton).intent().hunt().aim(), () -> skeleton + " has no bow");
    }

    private MobBody body(Mob mob) {
        return Objects.requireNonNull(this.known(mob).body(), () -> mob + " has no published state");
    }

    private AdoptedMob known(Mob mob) {
        return Objects.requireNonNull(this.simulation.mobs().adopted(mob), () -> mob + " has no turns");
    }
}
