package com.synsenetwork.vanadium.mixin.server.commands;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.locate.AsyncLocate;
import com.synsenetwork.vanadium.locate.LocateAnswer;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.ResourceOrTagArgument;
import net.minecraft.commands.arguments.ResourceOrTagKeyArgument;
import net.minecraft.server.commands.LocateCommand;
import net.minecraft.world.level.levelgen.structure.Structure;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

import java.util.function.ToIntFunction;

/**
 * Runs {@code /locate} in the background ({@link AsyncLocate}). Vanilla searches on the server thread, and everybody
 * waits for it.
 */
@Mixin(LocateCommand.class)
public abstract class LocateCommandMixin {
    @WrapMethod(method = "locateStructure")
    private static int vanadium$locateStructure(CommandSourceStack source,
            ResourceOrTagKeyArgument.Result<Structure> structure, Operation<Integer> original) {
        return vanadium$locate(source, structure.asPrintable(), asSource -> original.call(asSource, structure));
    }

    @WrapMethod(method = {"locateBiome", "locatePoi"})
    private static int vanadium$locateBiomeOrPoi(CommandSourceStack source, ResourceOrTagArgument.Result<?> target,
                                                 Operation<Integer> original) {
        return vanadium$locate(source, target.asPrintable(), asSource -> original.call(asSource, target));
    }

    @Unique
    private static int vanadium$locate(CommandSourceStack source, String target,
                                       ToIntFunction<CommandSourceStack> command) {
        VanadiumServer vanadium = VanadiumServer.instance();
        if (vanadium == null || !vanadium.asyncLocate().isEnabled()) {
            return command.applyAsInt(source);
        }

        vanadium.asyncLocate().locate(target, () -> LocateAnswer.of(source, command),
                answer -> answer.sendTo(source));
        return 1;
    }
}
