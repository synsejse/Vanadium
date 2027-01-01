package com.synsenetwork.vanadium.mixin.world.entity;

import com.synsenetwork.vanadium.spatial.CrowdGrid;
import com.synsenetwork.vanadium.spatial.CrowdMemberAccess;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.AABB;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Keeps the {@link CrowdGrid} of the entity's section in step with its bounding box, which vanilla changes without
 * telling the section. Every change goes through this one method, also those without a move.
 */
@Mixin(Entity.class)
public abstract class EntityCrowdMixin implements CrowdMemberAccess {
    @Unique
    private CrowdGrid.@Nullable Member<?> vanadium$crowdMember;

    @Override
    public CrowdGrid.@Nullable Member<?> vanadium$crowdMember() {
        return this.vanadium$crowdMember;
    }

    @Override
    public void vanadium$setCrowdMember(CrowdGrid.@Nullable Member<?> member) {
        this.vanadium$crowdMember = member;
    }

    @Inject(method = "setBoundingBox", at = @At("TAIL"))
    private void vanadium$moveInCrowd(AABB bb, CallbackInfo ci) {
        CrowdGrid.Member<?> member = this.vanadium$crowdMember;
        if (member != null) {
            member.moveTo(bb);
        }
    }
}
