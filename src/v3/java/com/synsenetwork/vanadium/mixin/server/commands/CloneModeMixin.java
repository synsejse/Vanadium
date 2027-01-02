package com.synsenetwork.vanadium.mixin.server.commands;

import com.synsenetwork.vanadium.clone.CloneModeAccess;
import org.spongepowered.asm.mixin.Mixin;

/** Lets a {@code /clone} that empties its source be told apart. */
@Mixin(targets = "net.minecraft.server.commands.CloneCommands$Mode")
public abstract class CloneModeMixin implements CloneModeAccess {
    @Override
    public boolean vanadium$isMove() {
        return ((Enum<?>) (Object) this).name().equals("MOVE");
    }
}
