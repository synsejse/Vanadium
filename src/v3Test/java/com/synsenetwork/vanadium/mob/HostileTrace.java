package com.synsenetwork.vanadium.mob;

import com.synsenetwork.vanadium.world.WorldSimulation;
import net.minecraft.world.entity.Mob;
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

    private MobBody body(Mob mob) {
        AdoptedMob known = this.simulation.mobs().adopted(mob);
        return Objects.requireNonNull(known == null ? null : known.body(), () -> mob + " has no turns");
    }
}
