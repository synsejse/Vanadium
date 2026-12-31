package com.synsenetwork.vanadium.mixin.server;

import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import com.synsenetwork.vanadium.VanadiumServer;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;
import net.minecraft.server.ServerTickRateManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.function.Supplier;

/**
 * Keeps vanilla from reporting the sprint of {@code /vanadium benchmark}, which sends a report of its own. A manual
 * {@code /tick sprint} keeps its message.
 */
@Mixin(ServerTickRateManager.class)
public abstract class ServerTickRateManagerMixin {
    @WrapWithCondition(method = "finishTickSprint", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/commands/CommandSourceStack;sendSuccess(Ljava/util/function/Supplier;Z)V"))
    private boolean vanadium$muteReportOfBenchmark(CommandSourceStack source, Supplier<Component> feedback,
                                                    boolean broadcastToOps) {
        VanadiumServer vanadium = VanadiumServer.instance();
        return vanadium == null || !vanadium.benchmark().isActive();
    }
}
