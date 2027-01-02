package com.synsenetwork.vanadium.mob;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.targeting.TargetingConditions;
import net.minecraft.world.entity.monster.Monster;
import net.minecraft.world.phys.AABB;

import java.util.ArrayList;
import java.util.List;

/**
 * Whom one type of hostile mob runs away from with vanilla's {@code AvoidEntityGoal}: cats for creepers, wolves for
 * skeletons. Mobs near each other share the search, as {@link NearbyCats} says.
 *
 * <p>One per level and type of mob. Server thread.
 */
final class Frights {
    /** As those of vanilla's goal. */
    private final TargetingConditions frightening = TargetingConditions.forCombat().range(NearbyCats.REACH);

    private final ServerLevel level;
    private final List<Class<? extends LivingEntity>> types;
    private final NearbyCats<LivingEntity> nearby;

    Frights(ServerLevel level, List<Class<? extends LivingEntity>> types) {
        this.level = level;
        this.types = types;
        this.nearby = new NearbyCats<>(this::find);
    }

    /** A search by class costs next to nothing where there is none. */
    private List<LivingEntity> find(AABB box) {
        List<LivingEntity> found = new ArrayList<>();
        for (Class<? extends LivingEntity> type : this.types) {
            found.addAll(this.level.getEntitiesOfClass(type, box));
        }
        return found;
    }

    /** At the beginning of a tick, and when the level closes. */
    void clear() {
        this.nearby.clear();
    }

    /** Whether there is somebody to run away from, which goes before a hunt. */
    boolean frighten(Monster mob) {
        AABB box = mob.getBoundingBox();
        List<LivingEntity> near = this.nearby.around(box);
        if (near.isEmpty()) {
            return false;
        }

        AABB reach = box.inflate(NearbyCats.REACH, NearbyCats.VERTICAL_REACH, NearbyCats.REACH);
        for (int i = 0; i < near.size(); i++) {
            LivingEntity other = near.get(i);
            if (other.getBoundingBox().intersects(reach) && this.frightening.test(this.level, mob, other)) {
                return true;
            }
        }
        return false;
    }
}
