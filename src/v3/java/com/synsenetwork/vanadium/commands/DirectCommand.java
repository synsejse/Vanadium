package com.synsenetwork.vanadium.commands;

import net.minecraft.commands.CommandResultCallback;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.MinecraftServer;
import org.jspecify.annotations.Nullable;

/**
 * What a player or the console has just entered and Minecraft has not got to yet. Nobody but the sender waits for the
 * result of such a command, so it may come later. A function, a sign, a command block, RCON and {@code /execute} go on
 * with the result at once, and Minecraft runs theirs in one piece.
 *
 * <p>One per Minecraft server. Server thread.
 */
public final class DirectCommand {
    /** Null if there is none. */
    private @Nullable CommandSourceStack source;

    /** Without a slash in front. Means nothing without a source. */
    private String command = "";

    public static DirectCommand of(MinecraftServer server) {
        return ((DirectCommandAccess) server).vanadium$directCommand();
    }

    /**
     * Before Minecraft runs what was entered. {@link #end} has to follow.
     *
     * @param command without a slash in front
     */
    public void begin(CommandSourceStack source, String command) {
        this.source = source.callback() == CommandResultCallback.EMPTY ? source : null;
        this.command = command;
    }

    public void end() {
        this.source = null;
    }

    /**
     * Whether this source has entered the command itself, and not another one that runs it. True once at most.
     *
     * @param name the first word of the command
     */
    public boolean take(CommandSourceStack source, String name) {
        if (source != this.source || !this.command.startsWith(name + " ")) {
            return false;
        }
        this.source = null;
        return true;
    }
}
