package com.synsenetwork.vanadium.mixin.world.entity;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.concurrent.Interactions;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/**
 * Two orbs can pick each other to merge into in the same tick, and several players can touch one. Each owns both sides
 * and is skipped when an orb is already gone, so its experience is given once.
 */
@Mixin(ExperienceOrb.class)
public abstract class ExperienceOrbMixin {
    @Shadow
    private int count;

    @Shadow
    private int age;

    @Shadow
    private static boolean canMerge(ExperienceOrb orb, int id, int value) {
        throw new AssertionError();
    }

    @WrapMethod(method = "merge")
    private void vanadium$merge(ExperienceOrb other, Operation<Void> original) {
        VanadiumServer vanadium = VanadiumServer.instance();
        if (vanadium != null && vanadium.interactions().enterPair(other, Interactions.Write.PAIR)) {
            try {
                if (!other.isRemoved() && !((ExperienceOrb) (Object) this).isRemoved()) {
                    original.call(other);
                }
            } finally {
                vanadium.interactions().exitPair();
            }
        } else {
            original.call(other);
        }
    }

    @WrapMethod(method = "playerTouch")
    private void vanadium$pickUpOnce(Player player, Operation<Void> original) {
        ExperienceOrb self = (ExperienceOrb) (Object) this;
        VanadiumServer vanadium = VanadiumServer.instance();
        if (vanadium != null && vanadium.interactions().enterPair(self, Interactions.Write.PAIR)) {
            try {
                if (!self.isRemoved() && player.isAlive()) {
                    original.call(player);
                }
            } finally {
                vanadium.interactions().exitPair();
            }
        } else {
            original.call(player);
        }
    }

    /**
     * Vanilla's method, but it asks again once the orb it found is its own: that one may just be picked up, or merge.
     */
    @WrapMethod(method = "tryMergeToExisting")
    private static boolean vanadium$growOnce(ServerLevel level, Vec3 pos, int value, Operation<Boolean> original) {
        VanadiumServer vanadium = VanadiumServer.instance();
        if (vanadium == null || !vanadium.interactions().isActive()) {
            return original.call(level, pos, value);
        }

        int id = level.getRandom().nextInt(ExperienceOrb.ORB_GROUPS_PER_AREA);
        for (ExperienceOrb orb : level.getEntities(EntityTypeTest.forClass(ExperienceOrb.class),
                AABB.ofSize(pos, 1, 1, 1), found -> canMerge(found, id, value))) {
            boolean scoped = vanadium.interactions().enter(orb, Interactions.Write.OTHER);
            try {
                if (!canMerge(orb, id, value)) {
                    continue;
                }

                ExperienceOrbMixin grown = (ExperienceOrbMixin) (Object) orb;
                grown.count++;
                grown.age = 0;
                return true;
            } finally {
                if (scoped) {
                    vanadium.interactions().exit();
                }
            }
        }
        return false;
    }
}
