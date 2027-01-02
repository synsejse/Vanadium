package com.synsenetwork.vanadium.roundtrip;

import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.minecraft.SharedConstants;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.UUIDUtil;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.Bootstrap;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The scene's texts are for a server without our classes, which would notice a mistake only in the live run. */
final class RoundTripSceneTest {
    private static final int CHUNK_BLOCKS = 16;
    private static final int REGION_CHUNKS = 32;

    @BeforeAll
    static void startMinecraft() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void theCornersAreInFourChunksOfFourRegions() {
        Set<String> chunks = new HashSet<>();
        Set<String> regions = new HashSet<>();
        for (String position : RoundTripScene.CORNER_BLOCKS.keySet()) {
            String[] coordinates = position.split(" ");
            int chunkX = Math.floorDiv(Integer.parseInt(coordinates[0]), CHUNK_BLOCKS);
            int chunkZ = Math.floorDiv(Integer.parseInt(coordinates[2]), CHUNK_BLOCKS);
            chunks.add(chunkX + " " + chunkZ);
            regions.add(Math.floorDiv(chunkX, REGION_CHUNKS) + " " + Math.floorDiv(chunkZ, REGION_CHUNKS));
        }

        int first = RoundTripScene.FIRST_CHUNK;
        int last = RoundTripScene.LAST_CHUNK;
        assertEquals(Set.of(first + " " + first, first + " " + last, last + " " + first, last + " " + last), chunks);
        assertEquals(4, regions.size());
    }

    @Test
    void minecraftKnowsTheBlocksOfTheCorners() throws CommandSyntaxException {
        for (String block : RoundTripScene.CORNER_BLOCKS.values()) {
            BlockStateParser.parseForBlock(BuiltInRegistries.BLOCK, block, false);
        }
    }

    @Test
    void bothFormsOfTheCowsUuidAreTheSame() {
        int[] ints = Stream.of(RoundTripScene.COW_INTS.split(",")).mapToInt(Integer::parseInt).toArray();
        assertEquals(UUID.fromString(RoundTripScene.COW_ID), UUIDUtil.uuidFromIntArray(ints));
    }

    @Test
    void thePlayerCanLogIn() {
        assertTrue(RoundTripScene.PLAYER.length() <= SharedConstants.MAX_PLAYER_NAME_LENGTH);
    }
}
