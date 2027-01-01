package com.synsenetwork.vanadium.mixin.world.entity.ai.behavior;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.poi.PoiSearch;
import net.minecraft.core.BlockPos;
import net.minecraft.core.GlobalPos;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.PathfinderMob;
import net.minecraft.world.entity.ai.behavior.AcquirePoi;
import net.minecraft.world.entity.ai.behavior.BehaviorControl;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.village.poi.PoiType;
import org.spongepowered.asm.mixin.Mixin;

import java.util.Optional;
import java.util.function.BiPredicate;
import java.util.function.Predicate;

/**
 * Vanilla searches for a path to up to five beds or job sites within the villager's tick, and the longest searches are
 * those that find none. Its other ways to make this behaviour all come through here.
 */
@Mixin(AcquirePoi.class)
public abstract class AcquirePoiMixin {
    @WrapMethod(method = "create(Ljava/util/function/Predicate;"
            + "Lnet/minecraft/world/entity/ai/memory/MemoryModuleType;"
            + "Lnet/minecraft/world/entity/ai/memory/MemoryModuleType;"
            + "ZLjava/util/Optional;Ljava/util/function/BiPredicate;)"
            + "Lnet/minecraft/world/entity/ai/behavior/BehaviorControl;")
    private static BehaviorControl<PathfinderMob> vanadium$searchOnWorkers(Predicate<Holder<PoiType>> poiType,
            MemoryModuleType<GlobalPos> memoryToValidate, MemoryModuleType<GlobalPos> memoryToAcquire,
            boolean onlyIfAdult, Optional<Byte> onPoiAcquisitionEvent, BiPredicate<ServerLevel, BlockPos> validPoi,
            Operation<BehaviorControl<PathfinderMob>> original) {
        BehaviorControl<PathfinderMob> vanilla = original.call(poiType, memoryToValidate, memoryToAcquire, onlyIfAdult,
                onPoiAcquisitionEvent, validPoi);
        return new PoiSearch(vanilla, poiType, memoryToValidate, memoryToAcquire, onlyIfAdult, onPoiAcquisitionEvent,
                validPoi);
    }
}
