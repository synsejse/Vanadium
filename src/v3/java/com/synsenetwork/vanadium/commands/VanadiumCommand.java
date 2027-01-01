package com.synsenetwork.vanadium.commands;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.context.CommandContext;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.turn.PoolUsage;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import org.jspecify.annotations.Nullable;

import static net.minecraft.commands.Commands.literal;

/**
 * {@code /vanadium status}, for operators: what the workers and the server thread do ({@link StatusReport}). One per
 * command dispatcher, which a server replaces on {@code /reload}. Server thread.
 */
public final class VanadiumCommand {
    /** What a command returns that did nothing. */
    private static final int FAILURE = 0;

    /** What the workers had done at the last status, whoever asked; null before the first. */
    private @Nullable PoolUsage lastUsage;

    public void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(literal("vanadium")
                .requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
                .executes(this::status)
                .then(literal("status").executes(this::status)));
    }

    private int status(CommandContext<CommandSourceStack> context) {
        VanadiumServer vanadium = VanadiumServer.instance();
        if (vanadium == null) {
            context.getSource().sendFailure(Component.literal("Vanadium: not running on this server"));
            return FAILURE;
        }

        PoolUsage usage = vanadium.turns().usage();
        PoolUsage last = this.lastUsage;
        this.lastUsage = usage;
        Component report = last == null
                ? StatusReport.of(vanadium, usage, "the start")
                : StatusReport.of(vanadium, usage.since(last), "the last status");
        context.getSource().sendSuccess(() -> report, false);
        return Command.SINGLE_SUCCESS;
    }
}
