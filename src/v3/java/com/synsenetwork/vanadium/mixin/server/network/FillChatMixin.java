package com.synsenetwork.vanadium.mixin.server.network;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.brigadier.ParseResults;
import com.synsenetwork.vanadium.fill.FillRequests;
import com.synsenetwork.vanadium.fill.FillRequestsAccess;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Tells a {@code /fill} that a player enters apart from one that a sign or a function runs for them. */
@Mixin(ServerGamePacketListenerImpl.class)
public abstract class FillChatMixin {
    @WrapOperation(method = {"performUnsignedChatCommand", "performSignedChatCommand"}, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/commands/Commands;performCommand("
                    + "Lcom/mojang/brigadier/ParseResults;Ljava/lang/String;)V"))
    private void vanadium$performDirectly(Commands commands, ParseResults<CommandSourceStack> parsed, String command,
                                          Operation<Void> original) {
        CommandSourceStack source = parsed.getContext().getSource();
        FillRequests requests = ((FillRequestsAccess) source.getServer()).vanadium$fillRequests();
        requests.beginDirect(source, command);
        try {
            original.call(commands, parsed, command);
        } finally {
            requests.endDirect();
        }
    }
}
