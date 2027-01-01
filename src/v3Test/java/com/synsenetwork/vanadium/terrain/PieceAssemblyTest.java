package com.synsenetwork.vanadium.terrain;

import net.minecraft.SharedConstants;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What {@link StructureChecks} compares with. There are no mixins here, so both loaders have vanilla's classes. */
@Timeout(60)
final class PieceAssemblyTest {
    private static final long SEED = 4711;
    private static final int STARTS = 8;

    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static List<PieceAssembly> beginAll(ClassLoader classes, PieceAssembly.Kind kind) {
        List<PieceAssembly> assemblies = new ArrayList<>();
        for (int i = 0; i < STARTS; i++) {
            assemblies.add(PieceAssembly.begin(classes, kind, SEED, new ChunkPos(i - STARTS / 2, 3 * i)));
        }
        return assemblies;
    }

    private static List<List<CompoundTag>> oneAfterTheOther(ClassLoader classes, PieceAssembly.Kind kind) {
        List<List<CompoundTag>> layouts = new ArrayList<>();
        for (int i = 0; i < STARTS; i++) {
            layouts.add(PieceAssembly.begin(classes, kind, SEED, new ChunkPos(i - STARTS / 2, 3 * i))
                    .finish().layout());
        }
        return layouts;
    }

    @ParameterizedTest
    @EnumSource
    void theCopiedClassesBuildTheSame(PieceAssembly.Kind kind) {
        List<List<CompoundTag>> layouts = oneAfterTheOther(new VanillaStructures(), kind);
        assertEquals(oneAfterTheOther(StructurePiece.class.getClassLoader(), kind), layouts);
        assertTrue(layouts.stream().allMatch(layout -> layout.size() > 1));
    }

    /** Vanilla fails the check that the mixins have to pass. If it didn't, the check would prove nothing. */
    @ParameterizedTest
    @EnumSource
    void vanillasStartsDisturbEachOther(PieceAssembly.Kind kind) {
        VanillaStructures vanilla = new VanillaStructures();
        List<PieceAssembly> assemblies = beginAll(vanilla, kind);
        PieceAssembly.finishInTurns(assemblies);
        assertNotEquals(oneAfterTheOther(vanilla, kind), assemblies.stream().map(PieceAssembly::layout).toList());
    }
}
