package com.synsenetwork.vanadium.mixin.world.level;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.MobSpawnSettings;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

import java.util.Optional;

/** Vanilla's rules for a place that was chosen for a mob, which ask the live level. Server thread. */
@Mixin(NaturalSpawner.class)
public interface SpawnRulesInvoker {
    /** @param distance the square of that to the nearest player, as for the others */
    @Invoker("isRightDistanceToPlayerAndSpawnPoint")
    static boolean vanadium$isRightDistance(ServerLevel level, ChunkAccess chunk, BlockPos.MutableBlockPos pos,
                                            double distance) {
        throw new AssertionError("the mixin is not applied");
    }

    @Invoker("getRandomSpawnMobAt")
    static Optional<MobSpawnSettings.SpawnerData> vanadium$chooseMob(ServerLevel level, StructureManager structures,
                                                                     ChunkGenerator generator, MobCategory category,
                                                                     RandomSource random, BlockPos pos) {
        throw new AssertionError("the mixin is not applied");
    }

    /** Vanilla's name has this spelling. */
    @Invoker("isValidSpawnPostitionForType")
    static boolean vanadium$isValidPosition(ServerLevel level, MobCategory category, StructureManager structures,
                                            ChunkGenerator generator, MobSpawnSettings.SpawnerData type,
                                            BlockPos.MutableBlockPos pos, double distance) {
        throw new AssertionError("the mixin is not applied");
    }

    /** Null, after a warning in the log, if the type isn't a mob's or can't be created. */
    @Invoker("getMobForSpawn")
    static @Nullable Mob vanadium$createMob(ServerLevel level, EntityType<?> type) {
        throw new AssertionError("the mixin is not applied");
    }

    @Invoker("isValidPositionForMob")
    static boolean vanadium$isValidForMob(ServerLevel level, Mob mob, double distance) {
        throw new AssertionError("the mixin is not applied");
    }
}
