package com.synsenetwork.vanadium.mixin.world.entity.ai.sensing;

import com.synsenetwork.vanadium.concurrent.StableDistance;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.sensing.NearestItemSensor;
import net.minecraft.world.entity.ai.sensing.NearestLivingEntitySensor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.util.Comparator;
import java.util.List;

/** Items and mobs move in their own ticks while these sensors sort them; see {@link StableDistance}. */
@Mixin({NearestItemSensor.class, NearestLivingEntitySensor.class})
public abstract class NearestEntitySensorMixin {
    @Redirect(method = {"doTick(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/Mob;)V",
            "doTick(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/LivingEntity;)V"},
            at = @At(value = "INVOKE", target = "Ljava/util/List;sort(Ljava/util/Comparator;)V"))
    private <T extends Entity> void vanadium$sortByDistance(List<T> entities, Comparator<? super T> comparator,
                                                            ServerLevel level, @Coerce LivingEntity body) {
        StableDistance.sortByDistance(entities, body);
    }
}
