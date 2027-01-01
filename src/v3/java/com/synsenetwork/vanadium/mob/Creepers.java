package com.synsenetwork.vanadium.mob;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.targeting.TargetingConditions;
import net.minecraft.world.entity.animal.feline.Cat;
import net.minecraft.world.entity.animal.feline.Ocelot;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.phys.AABB;

import java.util.ArrayList;
import java.util.List;

/**
 * Finds out what only vanilla's goals can do for a creeper that has turns: light its fuse beside its prey, and run
 * away from cats. Vanilla has the creeper from the tick on in which its {@code SwellGoal} would begin, so the fuse, its
 * sound and the explosion are vanilla's alone. The turns only ever see a fuse that is out or burns back.
 *
 * <p>One per level. Server thread.
 */
final class Creepers {
    /** As near as this to its prey vanilla's {@code SwellGoal} begins, in blocks. */
    private static final double FUSE_DISTANCE = 3.0;

    /** As those of vanilla's {@code AvoidEntityGoal}. */
    private final TargetingConditions frightening = TargetingConditions.forCombat().range(NearbyCats.REACH);

    private final ServerLevel level;
    private final NearbyCats<LivingEntity> cats;

    Creepers(ServerLevel level) {
        this.level = level;
        this.cats = new NearbyCats<>(this::findCats);
    }

    /** Whom vanilla's creepers run away from. A search by class costs next to nothing where there is none. */
    private List<LivingEntity> findCats(AABB box) {
        List<LivingEntity> found = new ArrayList<>(this.level.getEntitiesOfClass(Cat.class, box));
        found.addAll(this.level.getEntitiesOfClass(Ocelot.class, box));
        return found;
    }

    /** At the beginning of a tick, and when the level closes. */
    void clear() {
        this.cats.clear();
    }

    /** What vanilla's tick of a creeper begins with. */
    void coolFuse(Creeper creeper) {
        ((CreeperFuseAccess) creeper).vanadium$coolFuse();
    }

    /**
     * Whether vanilla's goal would go for the fuse in this tick. Before {@code commonTick}, which counts the ticks.
     * Vanilla begins goals in every other one, and would only keep the creeper waiting if it got it in between.
     */
    boolean wantsFuse(Creeper creeper) {
        return (creeper.tickCount + 1 + creeper.getId()) % Mob.UPDATE_GOAL_SELECTOR_EVERY_N_TICKS == 0
                && this.isAtPrey(creeper);
    }

    /** {@code SwellGoal.canUse} for a fuse that is out. The goal itself finds out whether the creeper sees its prey. */
    boolean isAtPrey(Creeper creeper) {
        LivingEntity target = creeper.getTarget();
        return target != null && !target.isDeadOrDying()
                && creeper.distanceToSqr(target) < FUSE_DISTANCE * FUSE_DISTANCE;
    }

    /** Whether there is somebody to run away from, which goes before a hunt. */
    boolean isFrightened(Creeper creeper) {
        AABB box = creeper.getBoundingBox();
        List<LivingEntity> near = this.cats.around(box);
        if (near.isEmpty()) {
            return false;
        }

        AABB reach = box.inflate(NearbyCats.REACH, NearbyCats.VERTICAL_REACH, NearbyCats.REACH);
        for (int i = 0; i < near.size(); i++) {
            LivingEntity cat = near.get(i);
            if (cat.getBoundingBox().intersects(reach) && this.frightening.test(this.level, creeper, cat)) {
                return true;
            }
        }
        return false;
    }
}
