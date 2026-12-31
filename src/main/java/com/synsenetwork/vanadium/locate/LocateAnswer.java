package com.synsenetwork.vanadium.locate;

import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.ComponentUtils;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.function.ToIntFunction;

/** What vanilla's {@code /locate} says when it runs in the background, for whoever ran it. */
public final class LocateAnswer implements CommandSource {
    private final List<Component> found = new ArrayList<>();

    /** Why it found nothing. */
    private @Nullable Component failure;

    private LocateAnswer() {
    }

    /** Runs the command as {@code source}. Any thread. */
    public static LocateAnswer of(CommandSourceStack source, ToIntFunction<CommandSourceStack> command)
            throws Exception {
        LocateAnswer answer = new LocateAnswer();
        try {
            command.applyAsInt(source.withSource(answer));
        } catch (Exception e) {
            // The command throws this, but neither a mixin's Operation nor the function declares it.
            if (!(e instanceof CommandSyntaxException syntax)) {
                throw e;
            }

            answer.failure = ComponentUtils.fromMessage(syntax.getRawMessage());
        }
        return answer;
    }

    /** Server thread. */
    public void sendTo(CommandSourceStack source) {
        for (Component message : this.found) {
            source.sendSuccess(() -> message, false);
        }
        if (this.failure != null) {
            source.sendFailure(this.failure);
        }
    }

    @Override
    public void sendSystemMessage(Component message) {
        this.found.add(message);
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
}
