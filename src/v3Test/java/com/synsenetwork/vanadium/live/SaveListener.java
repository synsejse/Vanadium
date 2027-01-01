package com.synsenetwork.vanadium.live;

import net.minecraft.commands.CommandSource;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

import static com.synsenetwork.vanadium.live.Checks.check;

/** Gives a save command and takes what it says, instead of a console or a player. Server thread. */
public final class SaveListener implements CommandSource {
    public static final String FLUSH = "save-all flush";
    public static final String SAVING = Component.translatable("commands.save.saving").getString();
    public static final String SAVED = Component.translatable("commands.save.success").getString();
    private static final String FAILED = Component.translatable("commands.save.failed").getString();

    private final List<String> messages = new ArrayList<>();

    public static SaveListener run(MinecraftServer server, String command) {
        SaveListener running = new SaveListener();
        server.getCommands().performPrefixedCommand(server.createCommandSourceStack().withSource(running), command);
        return running;
    }

    @Override
    public void sendSystemMessage(Component message) {
        this.messages.add(message.getString());
    }

    @Override
    public boolean acceptsSuccess() {
        return true;
    }

    @Override
    public boolean acceptsFailure() {
        return true;
    }

    @Override
    public boolean shouldInformAdmins() {
        return false;
    }

    public List<String> messages() {
        return this.messages;
    }

    /** What it was told after the save had begun, or null if nothing. */
    public @Nullable String end() {
        check(!this.messages.isEmpty() && this.messages.getFirst().equals(SAVING),
                () -> "the save did not begin: " + this.messages);
        check(this.messages.size() <= 2, () -> "the save ended twice: " + this.messages);
        return this.messages.size() == 1 ? null : this.messages.getLast();
    }

    public boolean hasSucceeded() {
        String end = this.end();
        check(end == null || end.equals(SAVED), () -> "the save failed: " + end);
        return end != null;
    }

    public boolean hasFailed(String part) {
        String end = this.end();
        check(end == null || end.startsWith(FAILED) && end.contains(part),
                () -> "the save did not report " + part + ": " + end);
        return end != null;
    }
}
