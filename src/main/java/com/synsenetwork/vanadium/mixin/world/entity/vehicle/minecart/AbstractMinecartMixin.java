package com.synsenetwork.vanadium.mixin.world.entity.vehicle.minecart;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.concurrent.Interactions;
import net.minecraft.world.entity.vehicle.minecart.AbstractMinecart;
import org.spongepowered.asm.mixin.Mixin;

/** Minecarts push each other one pair at a time. */
@Mixin(AbstractMinecart.class)
public abstract class AbstractMinecartMixin {
    /** Two minecarts share their speed when they touch, so both velocities are read and written together. */
    @WrapMethod(method = "pushOtherMinecart")
    private void vanadium$shareSpeed(AbstractMinecart other, double x, double z, Operation<Void> original) {
        VanadiumServer vanadium = VanadiumServer.instance();
        boolean scoped = vanadium != null
                && (vanadium.interactions().enterPair((AbstractMinecart) (Object) this, Interactions.Write.VELOCITY)
                || vanadium.interactions().enterPair(other, Interactions.Write.VELOCITY));
        try {
            original.call(other, x, z);
        } finally {
            if (scoped) {
                vanadium.interactions().exitPair();
            }
        }
    }
}
