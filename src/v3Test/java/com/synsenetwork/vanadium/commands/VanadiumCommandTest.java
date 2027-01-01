package com.synsenetwork.vanadium.commands;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.synsenetwork.vanadium.VanadiumServer;
import net.minecraft.SharedConstants;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Runs the command through its dispatcher, without a server. */
final class VanadiumCommandTest {
    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private final class Listener implements CommandSource {
        @Override
        public void sendSystemMessage(Component message) {
            VanadiumCommandTest.this.messages.add(message.getString());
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

    private final CommandDispatcher<CommandSourceStack> dispatcher = new CommandDispatcher<>();
    private final List<String> messages = new ArrayList<>();

    VanadiumCommandTest() {
        new VanadiumCommand().register(this.dispatcher);
    }

    /** It belongs to no level and no server, which the command must not need here. */
    private CommandSourceStack source(PermissionSet permissions) {
        return new CommandSourceStack(new Listener(), Vec3.ZERO, Vec2.ZERO, null, permissions,
                Component.literal("test"), null);
    }

    @Test
    void saysSoWhereNoServerRuns() throws CommandSyntaxException {
        assertNull(VanadiumServer.instance());

        for (String command : List.of("vanadium", "vanadium status")) {
            this.messages.clear();
            assertEquals(0, this.dispatcher.execute(command, this.source(LevelBasedPermissionSet.GAMEMASTER)));
            assertEquals(List.of("Vanadium: not running on this server"), this.messages);
        }
    }

    @Test
    void isOnlyThereForOperators() {
        for (PermissionSet tooLow : List.of(PermissionSet.NO_PERMISSIONS, LevelBasedPermissionSet.MODERATOR)) {
            for (String command : List.of("vanadium", "vanadium status")) {
                assertThrows(CommandSyntaxException.class,
                        () -> this.dispatcher.execute(command, this.source(tooLow)));
            }
        }
        assertEquals(List.of(), this.messages);
    }
}
