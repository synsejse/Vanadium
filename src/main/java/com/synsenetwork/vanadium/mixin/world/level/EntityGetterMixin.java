package com.synsenetwork.vanadium.mixin.world.level;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.entity.PlayerPositions;
import com.synsenetwork.vanadium.entity.PlayerPositionsAccess;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.EntityGetter;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;

import java.util.function.Predicate;

/** Which player is nearest, from {@link PlayerPositions} while a level has them. */
@Mixin(EntityGetter.class)
public interface EntityGetterMixin {
    @WrapMethod(method = "getNearestPlayer(DDDDLjava/util/function/Predicate;)"
            + "Lnet/minecraft/world/entity/player/Player;")
    private @Nullable Player vanadium$nearestPlayer(double x, double y, double z, double range,
                                                    @Nullable Predicate<Entity> predicate, Operation<Player> original) {
        PlayerPositions positions = this instanceof PlayerPositionsAccess level
                ? level.vanadium$playerPositions() : null;
        return positions != null
                ? positions.nearest(x, y, z, range, predicate) : original.call(x, y, z, range, predicate);
    }

    @WrapMethod(method = "hasNearbyAlivePlayer")
    private boolean vanadium$hasNearbyAlivePlayer(double x, double y, double z, double range,
                                                  Operation<Boolean> original) {
        PlayerPositions positions = this instanceof PlayerPositionsAccess level
                ? level.vanadium$playerPositions() : null;
        return positions != null ? positions.hasAliveWithin(x, y, z, range) : original.call(x, y, z, range);
    }
}
