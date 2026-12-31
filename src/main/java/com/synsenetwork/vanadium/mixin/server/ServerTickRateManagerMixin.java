package com.synsenetwork.vanadium.mixin.server;

import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import com.synsenetwork.vanadium.diagnostics.TickBenchmark;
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
    /** /vanadium benchmark drives a vanilla tick-sprint but sends its own report — mute vanilla's
     *  "Sprint completed with N ticks per second" while the benchmark owns the sprint. A manual
     *  /tick sprint keeps its message. */
    @WrapWithCondition(method = "finishTickSprint", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/commands/CommandSourceStack;sendSuccess(Ljava/util/function/Supplier;Z)V"))
    private boolean vanadium$muteReportOfBenchmark(CommandSourceStack source, Supplier<Component> feedback,
                                                    boolean broadcastToOps) {
        return !TickBenchmark.isActive();
    }
}
