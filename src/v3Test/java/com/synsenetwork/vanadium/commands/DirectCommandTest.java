package com.synsenetwork.vanadium.commands;

import net.minecraft.SharedConstants;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class DirectCommandTest {
    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private final DirectCommand direct = new DirectCommand();

    /** Of no level and no server, which nothing here asks for. */
    private final CommandSourceStack source = new CommandSourceStack(CommandSource.NULL, Vec3.ZERO, Vec2.ZERO, null,
            PermissionSet.NO_PERMISSIONS, Component.literal("test"), null);

    @Test
    void takesWhatWasEnteredOnce() {
        this.direct.begin(this.source, "locate biome minecraft:plains");
        assertFalse(this.direct.take(this.source, "fill"), "another command was taken");
        assertTrue(this.direct.take(this.source, "locate"));
        assertFalse(this.direct.take(this.source, "locate"), "a command was taken twice");
    }

    @Test
    void leavesWhatAnotherCommandRuns() {
        this.direct.begin(this.source, "execute run locate biome minecraft:plains");
        assertFalse(this.direct.take(this.source, "locate"));

        this.direct.begin(this.source, "locate biome minecraft:plains");
        assertFalse(this.direct.take(this.source.withPosition(new Vec3(1, 2, 3)), "locate"),
                "a command was taken from a source that did not enter it");
    }

    @Test
    void leavesWhatSomebodyWaitsFor() {
        CommandSourceStack observed = this.source.withCallback((_, _) -> {
        });
        this.direct.begin(observed, "locate biome minecraft:plains");
        assertFalse(this.direct.take(observed, "locate"));
    }

    @Test
    void endsWithTheCommand() {
        this.direct.begin(this.source, "locate biome minecraft:plains");
        this.direct.end();
        assertFalse(this.direct.take(this.source, "locate"));
    }
}
