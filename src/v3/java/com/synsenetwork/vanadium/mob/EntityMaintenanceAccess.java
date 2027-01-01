package com.synsenetwork.vanadium.mob;

/** What {@link MobMaintenance} needs of an entity that vanilla keeps to itself. Server thread. */
public interface EntityMaintenanceAccess {
    /**
     * Whether {@code Entity.baseTick} has nothing to count down, put out or clear in the entity's own state: not its
     * first tick, no boarding cooldown, fire, sprinting or swimming, and nothing left of a fluid.
     */
    boolean vanadium$isRoutineEntity();

    /** What {@code Entity.baseTick} notes in each tick of such an entity: its speed, and that its block can change. */
    void vanadium$noteEntityTick();
}
