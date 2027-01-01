package com.synsenetwork.vanadium.terrain;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureStart;

import java.util.List;
import java.util.function.Predicate;

/** A chunk that is in no level has no structures, and a worker must not ask the level for any. */
final class NoStructures extends StructureManager {
    NoStructures(ServerLevel level) {
        // Only what looks for structures uses the last one.
        super(level, level.getServer().getWorldGenSettings().options(), null);
    }

    @Override
    public List<StructureStart> startsForStructure(int sectionX, int sectionZ, Predicate<Structure> matcher) {
        return List.of();
    }
}
