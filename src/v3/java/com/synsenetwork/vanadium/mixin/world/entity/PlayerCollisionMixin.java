package com.synsenetwork.vanadium.mixin.world.entity;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.player.PlayerMovement;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/** Vanilla searches the blocks around a player for every move. Here a worker may have done that already. */
@Mixin(Entity.class)
public abstract class PlayerCollisionMixin {
    @WrapMethod(method = "collide(Lnet/minecraft/world/phys/Vec3;)Lnet/minecraft/world/phys/Vec3;")
    private Vec3 vanadium$collide(Vec3 movement, Operation<Vec3> original) {
        if ((Object) this instanceof ServerPlayer player) {
            Vec3 displacement = vanadium$solvedDisplacement(player, movement);
            if (displacement != null) {
                return displacement;
            }
        }
        return original.call(movement);
    }

    @Unique
    private static @Nullable Vec3 vanadium$solvedDisplacement(ServerPlayer player, Vec3 movement) {
        PlayerMovement playerMovement = PlayerMovement.of(player);
        return playerMovement == null ? null : playerMovement.displacement(player, movement);
    }
}
