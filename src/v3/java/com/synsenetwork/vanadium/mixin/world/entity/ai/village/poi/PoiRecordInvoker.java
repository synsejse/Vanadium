package com.synsenetwork.vanadium.mixin.world.entity.ai.village.poi;

import net.minecraft.world.entity.ai.village.poi.PoiRecord;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/** Claims the exact record the villager checked, without looking for it in other sections. Server thread. */
@Mixin(PoiRecord.class)
public interface PoiRecordInvoker {
    @Invoker("acquireTicket")
    boolean vanadium$acquireTicket();
}
