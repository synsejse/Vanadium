package com.synsenetwork.vanadium.mixin.world.inventory;

import net.minecraft.world.inventory.AbstractContainerMenu;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Whether the player is dragging items over slots. Vanilla takes any other click for the end of that. */
@Mixin(AbstractContainerMenu.class)
public interface AbstractContainerMenuAccessor {
    /** 0 if not. */
    @Accessor("quickcraftStatus")
    int vanadium$dragStatus();
}
