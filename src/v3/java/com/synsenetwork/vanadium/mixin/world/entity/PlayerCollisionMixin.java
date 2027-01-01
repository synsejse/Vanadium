package com.synsenetwork.vanadium.mixin.world.entity;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.synsenetwork.vanadium.player.Footing;
import com.synsenetwork.vanadium.player.PlayerMovement;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityFluidInteraction;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Optional;

/**
 * Vanilla searches the blocks around a player for every move: for what stops them, twice for what they stand on, and
 * for fluids. Here a worker may have done that already.
 */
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

    @WrapOperation(method = "checkSupportingBlock", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/Level;findSupportingBlock(Lnet/minecraft/world/entity/Entity;"
                    + "Lnet/minecraft/world/phys/AABB;)Ljava/util/Optional;"))
    private Optional<BlockPos> vanadium$findSupport(Level level, Entity entity, AABB area,
                                                    Operation<Optional<BlockPos>> original) {
        PlayerMovement playerMovement = entity instanceof ServerPlayer player ? PlayerMovement.of(player) : null;
        Footing footing = playerMovement == null ? null : playerMovement.footing((ServerPlayer) entity, area);
        return footing == null ? original.call(level, entity, area) : footing.support();
    }

    /** With a fluid left over from the last update, vanilla has to note that the player is out of it. */
    @WrapOperation(method = "updateFluidInteraction", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/EntityFluidInteraction;update("
                    + "Lnet/minecraft/world/entity/Entity;Z)Z"))
    private boolean vanadium$updateFluids(EntityFluidInteraction fluids, Entity entity, boolean ignoreCurrent,
                                          Operation<Boolean> original) {
        PlayerMovement playerMovement = entity instanceof ServerPlayer player ? PlayerMovement.of(player) : null;
        if (playerMovement != null
                && ((EntityFluidInteractionAccessor) fluids).vanadium$fluidTrackers().isEmpty()
                && playerMovement.isDry((ServerPlayer) entity)) {
            return false;
        }
        return original.call(fluids, entity, ignoreCurrent);
    }

    /** Right before the step sound and the game event. */
    @Inject(method = "vibrationAndSoundEffectsFromBlock", at = @At("HEAD"))
    private void vanadium$noteFootstep(BlockPos pos, BlockState blockState, boolean shouldSound, boolean shouldVibrate,
                                       Vec3 clippedMovement, CallbackInfoReturnable<Boolean> cir) {
        PlayerMovement playerMovement =
                (Object) this instanceof ServerPlayer player ? PlayerMovement.of(player) : null;
        if (playerMovement != null) {
            playerMovement.noteFootstep();
        }
    }
}
