package com.synsenetwork.vanadium.mob;

import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;

/**
 * Stands in for vanilla's {@code baseTick} of a mob that follows its turns. Nearly all of it counts down what isn't
 * running, and looks for fluids, walls, portals and leashes that aren't there. Where all of that is certain
 * ({@link #isRoutine}), a few notes and the mob's voice are left. It counts nothing down by itself: with the first
 * cooldown or anything else out of the ordinary, vanilla's whole method runs, so there is no second version of any
 * timer that handing the mob back or saving it could lose.
 *
 * <p>One per level. Server thread.
 */
final class MobMaintenance {
    /** In each tick a mob makes a sound with a chance of its {@code ambientSoundTime} in so many, as in vanilla. */
    private static final int AMBIENT_SOUND_CHANCE = 1000;

    private final MobProjection projection;

    MobMaintenance(MobProjection projection) {
        this.projection = projection;
    }

    /**
     * Whether vanilla's {@code baseTick} would only do what {@link #tick} does. To be asked right before that: a
     * landing or an attack in the same tick can have changed anything since the mob was found suitable for turns.
     */
    boolean isRoutine(AdoptedMob known) {
        Mob mob = known.mob;
        boolean unharmed = !mob.isDeadOrDying() && mob.hurtTime <= 0 && mob.damageCooldownTime <= 0
                && mob.getRemainingFireTicks() <= 0 && mob.getActiveEffects().isEmpty()
                && mob.getAirSupply() >= mob.getMaxAirSupply();
        // A leash from the save has data before it has a holder.
        boolean free = !mob.isPassenger() && !mob.mayBeLeashed() && mob.portalProcess == null
                && !mob.isOnPortalCooldown() && !mob.isInPowderSnow && !mob.wasInPowderSnow;
        if (!unharmed || !free) {
            return false;
        }

        // A hostile mob remembers whom it has hit for as long as that one lives.
        LivingEntity victim = mob.getLastHurtMob();
        return (victim == null || victim.isAlive())
                && ((EquipmentAccess) mob).vanadium$isUnequipped()
                && ((EntityMaintenanceAccess) mob).vanadium$isRoutineEntity()
                && ((LivingMaintenanceAccess) mob).vanadium$isUnharassed()
                // So there is no fluid around it and no block at its eyes, and it isn't below the world.
                && this.projection.isProven(known);
    }

    /** Vanilla's {@code baseTick} of a mob for which {@link #isRoutine} holds. */
    void tick(Mob mob) {
        ((LivingMaintenanceAccess) mob).vanadium$noteLivingTick(mob.blockPosition());
        ((EntityMaintenanceAccess) mob).vanadium$noteEntityTick();
        mob.yHeadRotO = mob.yHeadRot;
        mob.yBodyRotO = mob.yBodyRot;

        // Last, as in vanilla: a mod's sound may do anything.
        if (mob.getRandom().nextInt(AMBIENT_SOUND_CHANCE) < mob.ambientSoundTime++) {
            mob.ambientSoundTime = -mob.getAmbientSoundInterval();
            mob.playAmbientSound();
        }
    }
}
