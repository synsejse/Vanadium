package com.synsenetwork.vanadium.mixin.server.commands;

import com.synsenetwork.vanadium.fill.FillModeAccess;
import net.minecraft.server.commands.FillCommand;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/** Lets a {@code /fill} that is done in visits use vanilla's own modes. */
@Mixin(targets = "net.minecraft.server.commands.FillCommand$Mode")
public abstract class FillModeMixin implements FillModeAccess {
    @Shadow
    @Final
    public FillCommand.Filter filter;

    @Shadow
    @Final
    public FillCommand.Affector affector;

    @Override
    public FillCommand.Affector vanadium$affector() {
        return this.affector;
    }

    @Override
    public FillCommand.Filter vanadium$filter() {
        return this.filter;
    }
}
