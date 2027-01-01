package com.synsenetwork.vanadium.mixin.world.level;

import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.LocalMobCapCalculator;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.PotentialCalculator;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/** Only {@code NaturalSpawner.createState}, which scans the level, can make a state otherwise. */
@Mixin(NaturalSpawner.SpawnState.class)
public interface SpawnCountStateAccessor {
    @Invoker("<init>")
    static NaturalSpawner.SpawnState vanadium$create(int spawnableChunkCount,
                                                     Object2IntOpenHashMap<MobCategory> mobCategoryCounts,
                                                     PotentialCalculator spawnPotential,
                                                     LocalMobCapCalculator localMobCapCalculator) {
        throw new AssertionError("the mixin is not applied");
    }
}
