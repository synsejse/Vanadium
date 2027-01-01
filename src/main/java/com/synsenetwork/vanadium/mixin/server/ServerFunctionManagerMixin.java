package com.synsenetwork.vanadium.mixin.server;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.tick.CurrentWave;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.functions.CommandFunction;
import net.minecraft.server.ServerFunctionManager;
import org.spongepowered.asm.mixin.Mixin;

/**
 * A function may do anything. One that an advancement or an enchantment starts from an entity's tick runs after the
 * wave.
 */
@Mixin(ServerFunctionManager.class)
public abstract class ServerFunctionManagerMixin {
    @WrapMethod(method = "execute")
    private void vanadium$executeAfterWave(CommandFunction<CommandSourceStack> function, CommandSourceStack sender,
                                           Operation<Void> original) {
        CurrentWave.runAfterParallelWave(() -> original.call(function, sender));
    }
}
