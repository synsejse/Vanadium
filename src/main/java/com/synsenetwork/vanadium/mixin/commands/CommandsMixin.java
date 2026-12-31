package com.synsenetwork.vanadium.mixin.commands;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.tick.TickAttempt;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.execution.ExecutionContext;
import org.spongepowered.asm.mixin.Mixin;

import java.util.function.Consumer;

/** A command must not run twice, so it waits for the chunks it needs, also when a tick runs it. */
@Mixin(Commands.class)
public abstract class CommandsMixin {
    @WrapMethod(method = "executeCommandInContext")
    private static void vanadium$waitForChunks(CommandSourceStack context,
                                               Consumer<ExecutionContext<CommandSourceStack>> config,
                                               Operation<Void> original) {
        TickAttempt.waiting(() -> original.call(context, config));
    }
}
