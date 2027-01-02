package com.synsenetwork.vanadium.integration;

import net.minecraft.commands.CommandSource;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Keeps what the server says to whoever enters a command with this source. Server thread. */
final class Replies implements CommandSource {
    private final List<Component> messages = new ArrayList<>();

    @Override
    public void sendSystemMessage(Component message) {
        this.messages.add(message);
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

    /** All since the last call, each as its key and arguments. */
    List<String> take() {
        List<String> texts = new ArrayList<>();
        for (Component message : this.messages) {
            // A failure is the only sibling of an empty text.
            Component inner = message.getSiblings().isEmpty() ? message : message.getSiblings().getFirst();
            texts.add(inner.getContents() instanceof TranslatableContents contents
                    ? contents.getKey() + Arrays.toString(contents.getArgs()) : inner.getString());
        }
        this.messages.clear();
        return texts;
    }
}
