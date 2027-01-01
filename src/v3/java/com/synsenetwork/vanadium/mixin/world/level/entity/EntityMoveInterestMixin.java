package com.synsenetwork.vanadium.mixin.world.level.entity;

import com.synsenetwork.vanadium.interest.InterestMember;
import com.synsenetwork.vanadium.interest.InterestedEntityAccess;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.EntityAccess;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Keeps the entity's {@link InterestMember} in its chunk. Every move gets to this callback at once, and to this place
 * in it if the section is another one: before vanilla begins or ends to track the entity there.
 */
@Mixin(targets = "net.minecraft.world.level.entity.PersistentEntitySectionManager$Callback")
public abstract class EntityMoveInterestMixin {
    @Shadow
    @Final
    private EntityAccess entity;

    @Inject(method = "onMove", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/entity/PersistentEntitySectionManager$Callback;updateStatus("
                    + "Lnet/minecraft/world/level/entity/Visibility;"
                    + "Lnet/minecraft/world/level/entity/Visibility;)V"))
    private void vanadium$moveInterest(CallbackInfo ci) {
        if (this.entity instanceof Entity moved) {
            InterestMember member = ((InterestedEntityAccess) moved).vanadium$interest();
            if (member != null) {
                member.moveTo(moved.chunkPosition().x(), moved.chunkPosition().z());
            }
        }
    }
}
