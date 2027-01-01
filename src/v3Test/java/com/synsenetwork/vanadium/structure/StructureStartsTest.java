package com.synsenetwork.vanadium.structure;

import net.minecraft.SharedConstants;
import net.minecraft.core.HolderSet;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.structures.EndCityStructure;
import net.minecraft.world.level.levelgen.structure.structures.NetherFortressStructure;
import net.minecraft.world.level.levelgen.structure.structures.StrongholdStructure;
import net.minecraft.world.level.levelgen.structure.structures.WoodlandMansionStructure;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Which structures may leave Minecraft's thread. What workers make of them is for the live run. */
final class StructureStartsTest {
    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static final Structure.StructureSettings SETTINGS = new Structure.StructureSettings(HolderSet.empty());

    /** As a mod would derive one, with state of its own. */
    private static final class ModdedStronghold extends StrongholdStructure {
        ModdedStronghold() {
            super(SETTINGS);
        }
    }

    @Test
    void structuresWithStateOfTheirOwnMayLeave() {
        assertTrue(StructureStarts.isPrivate(new StrongholdStructure(SETTINGS)));
        assertTrue(StructureStarts.isPrivate(new NetherFortressStructure(SETTINGS)));
        assertTrue(StructureStarts.isPrivate(new WoodlandMansionStructure(SETTINGS)));
    }

    @Test
    void sharedAndUnknownOnesStay() {
        assertFalse(StructureStarts.isPrivate(new EndCityStructure(SETTINGS)));
        assertFalse(StructureStarts.isPrivate(new ModdedStronghold()));
    }

    /** Otherwise every level would keep all of its structures on Minecraft's thread. */
    @Test
    void minecraftsOwnPartsAreKnown() {
        assertNull(StructureStarts.findUnknownPart());
    }
}
