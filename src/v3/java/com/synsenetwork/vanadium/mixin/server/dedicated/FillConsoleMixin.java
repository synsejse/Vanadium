package com.synsenetwork.vanadium.mixin.server.dedicated;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.synsenetwork.vanadium.fill.FillRequests;
import com.synsenetwork.vanadium.fill.FillRequestsAccess;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.server.dedicated.DedicatedServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Tells a {@code /fill} from the console apart from one that somebody waits for, such as RCON. */
@Mixin(DedicatedServer.class)
public abstract class FillConsoleMixin {
    @WrapOperation(method = "handleConsoleInputs", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/commands/Commands;performPrefixedCommand("
                    + "Lnet/minecraft/commands/CommandSourceStack;Ljava/lang/String;)V"))
    private void vanadium$performDirectly(Commands commands, CommandSourceStack source, String command,
                                          Operation<Void> original) {
        FillRequests requests = ((FillRequestsAccess) this).vanadium$fillRequests();
        requests.beginDirect(source, Commands.trimOptionalPrefix(command));
        try {
            original.call(commands, source, command);
        } finally {
            requests.endDirect();
        }
    }
}
