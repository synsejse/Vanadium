package com.synsenetwork.vanadium.mixin.world.level.block;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.tick.CurrentWave;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.StructureBlock;
import net.minecraft.world.level.block.entity.StructureBlockEntity;
import org.spongepowered.asm.mixin.Mixin;

/** Redstone makes a structure block place up to 48 blocks each way, far into regions that other threads are ticking. */
@Mixin(StructureBlock.class)
public abstract class StructureBlockMixin {
    @WrapMethod(method = "trigger")
    private void vanadium$triggerAfterWave(ServerLevel level, StructureBlockEntity structureBlock,
                                           Operation<Void> original) {
        CurrentWave.runAfterParallelWave(() -> original.call(level, structureBlock));
    }
}
