package com.synsenetwork.vanadium.mixin.server.level;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.entity.PlayerPositions;
import com.synsenetwork.vanadium.entity.PlayerPositionsAccess;
import net.minecraft.server.level.ServerEntityGetter;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.targeting.TargetingConditions;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

import java.util.List;

/**
 * The nearest entity that meets some conditions, measured first and tested second: vanilla looks for a line of sight to
 * every candidate, however far. {@code getNearestPlayer} comes here with the level's list of players.
 */
@Mixin(ServerEntityGetter.class)
public interface ServerEntityGetterMixin {
    @Shadow
    ServerLevel getLevel();

    @WrapMethod(method = "getNearestEntity(Ljava/util/List;"
            + "Lnet/minecraft/world/entity/ai/targeting/TargetingConditions;Lnet/minecraft/world/entity/LivingEntity;"
            + "DDD)Lnet/minecraft/world/entity/LivingEntity;")
    private @Nullable LivingEntity vanadium$nearest(List<? extends LivingEntity> entities,
                                                    TargetingConditions conditions, @Nullable LivingEntity source,
                                                    double x, double y, double z, Operation<LivingEntity> original) {
        if (!Vanadium.config().fastPaths) {
            return original.call(entities, conditions, source, x, y, z);
        }

        ServerLevel level = this.getLevel();
        if (entities == level.players()) {
            PlayerPositions positions = ((PlayerPositionsAccess) level).vanadium$playerPositions();
            if (positions != null) {
                return positions.nearest(level, conditions, source, x, y, z);
            }
        }
        double best = Double.POSITIVE_INFINITY;
        LivingEntity nearest = null;
        for (LivingEntity entity : entities) {
            double distance = entity.distanceToSqr(x, y, z);
            if (distance >= best || !conditions.test(level, source, entity)) {
                continue;
            }

            best = distance;
            nearest = entity;
        }
        return nearest;
    }
}
