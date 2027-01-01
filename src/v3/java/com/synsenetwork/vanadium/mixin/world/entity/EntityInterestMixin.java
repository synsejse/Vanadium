package com.synsenetwork.vanadium.mixin.world.entity;

import com.synsenetwork.vanadium.interest.InterestMember;
import com.synsenetwork.vanadium.interest.InterestedEntityAccess;
import com.synsenetwork.vanadium.interest.PassengerRanges;
import net.minecraft.world.entity.Entity;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Holds the entity's {@link InterestMember}, whose range depends on the passengers. */
@Mixin(Entity.class)
public abstract class EntityInterestMixin implements InterestedEntityAccess {
    @Unique
    private @Nullable InterestMember vanadium$interest;

    @Override
    public @Nullable InterestMember vanadium$interest() {
        return this.vanadium$interest;
    }

    @Override
    public void vanadium$setInterest(@Nullable InterestMember member) {
        this.vanadium$interest = member;
    }

    @Inject(method = {"addPassenger", "removePassenger"}, at = @At("RETURN"))
    private void vanadium$updateRange(Entity passenger, CallbackInfo ci) {
        PassengerRanges.update((Entity) (Object) this);
    }
}
