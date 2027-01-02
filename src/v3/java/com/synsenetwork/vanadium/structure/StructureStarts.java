package com.synsenetwork.vanadium.structure;

import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.CheckerboardColumnBiomeSource;
import net.minecraft.world.level.biome.FixedBiomeSource;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.biome.TheEndBiomeSource;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.levelgen.FlatLevelSource;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import net.minecraft.world.level.levelgen.structure.placement.StructurePlacement;
import net.minecraft.world.level.levelgen.structure.structures.BuriedTreasureStructure;
import net.minecraft.world.level.levelgen.structure.structures.DesertPyramidStructure;
import net.minecraft.world.level.levelgen.structure.structures.EndCityStructure;
import net.minecraft.world.level.levelgen.structure.structures.IglooStructure;
import net.minecraft.world.level.levelgen.structure.structures.JigsawStructure;
import net.minecraft.world.level.levelgen.structure.structures.JungleTempleStructure;
import net.minecraft.world.level.levelgen.structure.structures.MineshaftStructure;
import net.minecraft.world.level.levelgen.structure.structures.NetherFortressStructure;
import net.minecraft.world.level.levelgen.structure.structures.NetherFossilStructure;
import net.minecraft.world.level.levelgen.structure.structures.OceanMonumentStructure;
import net.minecraft.world.level.levelgen.structure.structures.OceanRuinStructure;
import net.minecraft.world.level.levelgen.structure.structures.RuinedPortalStructure;
import net.minecraft.world.level.levelgen.structure.structures.ShipwreckStructure;
import net.minecraft.world.level.levelgen.structure.structures.StrongholdStructure;
import net.minecraft.world.level.levelgen.structure.structures.SwampHutStructure;
import net.minecraft.world.level.levelgen.structure.structures.WoodlandMansionStructure;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * Which new chunks of a level have their structure starts created by a worker. That takes long only where the grid of
 * a structure meets the chunk, and is safe beside others only for code that shares nothing that changes. So Minecraft's
 * own structures are listed by their exact class, and whatever a mod adds stays on the one thread that vanilla uses.
 * Also whether workers look for the structures that reach into a chunk. One per level. Any thread, once the level knows
 * its {@link RingPositions}.
 */
public final class StructureStarts {
    private static final Logger LOGGER = LogManager.getLogger("Vanadium");

    /** An attempt at one of these only changes its own pieces, choices and random source. */
    private static final Set<Class<? extends Structure>> PRIVATE_STRUCTURES = Set.of(
            BuriedTreasureStructure.class, DesertPyramidStructure.class, EndCityStructure.class, IglooStructure.class,
            JigsawStructure.class, JungleTempleStructure.class, MineshaftStructure.class,
            NetherFortressStructure.class, NetherFossilStructure.class, OceanMonumentStructure.class,
            OceanRuinStructure.class, RuinedPortalStructure.class, ShipwreckStructure.class,
            StrongholdStructure.class, SwampHutStructure.class, WoodlandMansionStructure.class);

    /** What the structures ask for heights and biomes. */
    private static final Set<Class<?>> KNOWN_GENERATORS =
            Set.of(NoiseBasedChunkGenerator.class, FlatLevelSource.class);
    private static final Set<Class<?>> KNOWN_BIOME_SOURCES = Set.of(CheckerboardColumnBiomeSource.class,
            FixedBiomeSource.class, MultiNoiseBiomeSource.class, TheEndBiomeSource.class);

    /** The parts that data packs put structures together from, whose types a mod can add to. */
    private static final List<Registry<?>> PART_TYPES = List.of(BuiltInRegistries.STRUCTURE_PLACEMENT,
            BuiltInRegistries.STRUCTURE_POOL_ELEMENT, BuiltInRegistries.POOL_ALIAS_BINDING_TYPE,
            BuiltInRegistries.HEIGHT_PROVIDER_TYPE);

    /** @param arePrivate whether a worker may try all structures of the set */
    private record Candidates(StructurePlacement placement, boolean arePrivate) {
    }

    private final ChunkGeneratorStructureState state;

    /** Those that the level can have. Empty if nothing may leave Minecraft's thread. */
    private final List<Candidates> sets = new ArrayList<>();

    private final boolean areReferencesForWorker;

    /** Says in the log what stays on Minecraft's thread because of a mod. */
    public StructureStarts(ResourceKey<Level> dimension, ChunkGenerator generator,
            ChunkGeneratorStructureState state) {
        this.state = state;
        this.areReferencesForWorker = !state.possibleStructureSets().isEmpty()
                && KNOWN_GENERATORS.contains(generator.getClass());
        if (state.possibleStructureSets().isEmpty()) {
            return;
        }

        String obstacle = findObstacle(generator);
        if (obstacle != null) {
            LOGGER.info("All structures of new chunks in {} are created one after the other, because of {}",
                    dimension.identifier(), obstacle);
            return;
        }

        Set<String> unknown = new TreeSet<>();
        for (Holder<StructureSet> set : state.possibleStructureSets()) {
            boolean arePrivate = true;
            for (StructureSet.StructureSelectionEntry entry : set.value().structures()) {
                if (!isPrivate(entry.structure().value())) {
                    arePrivate = false;
                    unknown.add(entry.structure().getRegisteredName());
                }
            }
            this.sets.add(new Candidates(set.value().placement(), arePrivate));
        }
        if (!unknown.isEmpty()) {
            LOGGER.info("These structures of mods are created one after the other in {}: {}", dimension.identifier(),
                    String.join(", ", unknown));
        }
    }

    /** What keeps all structures of a level on Minecraft's thread, for the log, or null. */
    private static @Nullable String findObstacle(ChunkGenerator generator) {
        if (!KNOWN_GENERATORS.contains(generator.getClass())) {
            return "its chunk generator, which Vanadium doesn't know";
        }
        if (!KNOWN_BIOME_SOURCES.contains(generator.getBiomeSource().getClass())) {
            return "its biome source, which Vanadium doesn't know";
        }

        Identifier part = findUnknownPart();
        return part == null ? null : "the structure part " + part + " of a mod";
    }

    /** A structure can use it without being of an unknown class itself. */
    static @Nullable Identifier findUnknownPart() {
        for (Registry<?> types : PART_TYPES) {
            for (Identifier type : types.keySet()) {
                if (!type.getNamespace().equals(Identifier.DEFAULT_NAMESPACE)) {
                    return type;
                }
            }
        }
        return null;
    }

    /** Whether several threads may create starts of it at the same time. A subclass may do anything. */
    static boolean isPrivate(Structure structure) {
        return PRIVATE_STRUCTURES.contains(structure.getClass());
    }

    /**
     * Whether a worker creates the starts of this chunk. It doesn't if no structure can start there, which is soon
     * found out, or if one of those that can has to stay on Minecraft's thread.
     */
    public boolean areForWorker(ChunkPos pos) {
        boolean isAnyPossible = false;
        for (Candidates set : this.sets) {
            if (!set.placement.isStructureChunk(this.state, pos.x(), pos.z())) {
                continue;
            }
            if (!set.arePrivate) {
                return false;
            }
            isAnyPossible = true;
        }
        return isAnyPossible;
    }

    /**
     * Whether a worker looks for the structures that reach into a new chunk. It doesn't in a level without structures,
     * nor for a generator that may have a way of its own to do it. Structures of mods don't matter here, because all
     * that is asked of them is known by then.
     */
    public boolean areReferencesForWorker() {
        return this.areReferencesForWorker;
    }
}
