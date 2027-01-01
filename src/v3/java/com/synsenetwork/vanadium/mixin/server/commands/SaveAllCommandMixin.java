package com.synsenetwork.vanadium.mixin.server.commands;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.mojang.brigadier.Command;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.synsenetwork.vanadium.save.WorldSaves;
import com.synsenetwork.vanadium.save.WorldSavesAccess;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.commands.SaveAllCommand;
import org.spongepowered.asm.mixin.Mixin;

/**
 * Vanilla's {@code /save-all flush} holds the server until the disk has everything. Here it succeeds once the save has
 * begun, and {@link WorldSaves} reports the end to the same source, in vanilla's words.
 */
@Mixin(SaveAllCommand.class)
public abstract class SaveAllCommandMixin {
    @WrapMethod(method = "saveAll")
    private static int vanadium$startFlush(CommandSourceStack source, boolean flush, Operation<Integer> original)
            throws CommandSyntaxException {
        WorldSaves saves = WorldSavesAccess.of(source.getServer());
        if (!flush) {
            saves.requireIdle();
            return original.call(source, false);
        }
        saves.startFlush(source);
        return Command.SINGLE_SUCCESS;
    }
}
