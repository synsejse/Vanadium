package com.synsenetwork.vanadium.mob;

import com.synsenetwork.vanadium.world.WorldSimulation;
import net.minecraft.world.entity.Mob;

/** Shows whether a mob with turns can do without vanilla's {@code baseTick}, and does what is left. Server thread. */
public final class MaintenanceTrace {
    private final WorldSimulation simulation;
    private final Mob mob;

    public MaintenanceTrace(WorldSimulation simulation, Mob mob) {
        this.simulation = simulation;
        this.mob = mob;
    }

    public boolean isAdopted() {
        return this.simulation.mobs().adopted(this.mob) != null;
    }

    /** Whether the mob has turns, and its next tick needs nothing of vanilla's if nothing changes before. */
    public boolean isRoutine() {
        AdoptedMob known = this.simulation.mobs().adopted(this.mob);
        return known != null && this.simulation.mobs().maintenance().isRoutine(known);
    }

    /** One more of these ticks, for a mob that {@link #isRoutine}. */
    public void tick() {
        this.simulation.mobs().maintenance().tick(this.mob);
    }
}
