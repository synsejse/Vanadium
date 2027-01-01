package com.synsenetwork.vanadium.spawning;

import net.minecraft.world.entity.MobCategory;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What a count says of players near and far from each other, also with mobs that came after it. */
final class PlayerCapsTest {
    private static final MobCategory ANIMAL = MobCategory.CREATURE;
    private static final int MAX_ANIMALS = ANIMAL.getMaxInstancesPerChunk();

    /** Chunks from one player to another who shares no mob with them. */
    private static final int FAR = 100;

    private final CountedMobs mobs = new CountedMobs();

    @Test
    void distantPacksCountForTheirOwnPlayerOnly() {
        SpawnWorld.addPack(this.mobs, ANIMAL, MAX_ANIMALS, 1, 0);
        SpawnWorld.addPack(this.mobs, ANIMAL, MAX_ANIMALS - 1, FAR, FAR);
        PlayerCaps caps = SpawnWorld.capsOf(this.mobs.capture(SpawnWorld.playersIn(0, 0, FAR, FAR)));

        assertEquals(MAX_ANIMALS, caps.count(new UUID(0, 0), ANIMAL));
        assertEquals(MAX_ANIMALS - 1, caps.count(new UUID(0, 1), ANIMAL));
        assertEquals(-1, caps.count(new UUID(0, 2), ANIMAL));
        assertFalse(caps.hasRoom(ANIMAL, 0, 0), "the first player has no room left");
        assertTrue(caps.hasRoom(ANIMAL, FAR, FAR), "the distant pack is not full");
        assertTrue(caps.hasRoom(MobCategory.MONSTER, 0, 0), "animals fill the cap of monsters");
        assertFalse(caps.hasRoom(ANIMAL, FAR / 2, FAR / 2), "something spawns where no player is");
    }

    /** The pack is near the first player. Where only he is near there is no room, but his neighbour brings some. */
    @Test
    void oneOfTwoOverlappingPlayersWithRoomIsEnough() {
        SpawnWorld.addPack(this.mobs, ANIMAL, MAX_ANIMALS, -6, 0);
        PlayerCaps caps = SpawnWorld.capsOf(this.mobs.capture(SpawnWorld.playersIn(0, 0, 6, 0)));

        assertEquals(MAX_ANIMALS, caps.count(0, ANIMAL));
        assertEquals(0, caps.count(1, ANIMAL));
        assertFalse(caps.hasRoom(ANIMAL, -4, 0));
        assertTrue(caps.hasRoom(ANIMAL, 3, 0));
    }

    /** One pack between both fills the caps of both, and mobs after the count do the same. */
    @Test
    void mobsAfterTheCountTakeRoomFromEveryPlayerNearby() {
        SpawnWorld.addPack(this.mobs, ANIMAL, MAX_ANIMALS - 1, 3, 0);
        MobHeadroom headroom = new MobHeadroom(
                SpawnWorld.capsOf(this.mobs.capture(SpawnWorld.playersIn(0, 0, 6, 0))));
        assertTrue(headroom.hasRoom(ANIMAL, 3, 0));

        // Near the second one only.
        headroom.add(ANIMAL, 12, 0);
        assertFalse(headroom.hasRoom(ANIMAL, 12, 0));
        assertTrue(headroom.hasRoom(ANIMAL, 3, 0), "the first player still has room");

        headroom.add(ANIMAL, 3, 0);
        assertFalse(headroom.hasRoom(ANIMAL, 3, 0));
        assertTrue(headroom.hasRoom(MobCategory.MONSTER, 3, 0));
        headroom.add(ANIMAL, FAR, FAR);
    }

    /** On both sides of the origin, against vanilla's rule written out. */
    @Test
    void agreesWithACountOfEachChunk() {
        Random random = new Random(7);
        int[] places = new int[24];
        for (int i = 0; i < places.length; i++) {
            places[i] = random.nextInt(-20, 20);
        }
        List<SpawnMember> members = new ArrayList<>();
        for (int i = 0; i < 150; i++) {
            SpawnMember member = SpawnWorld.mob(ANIMAL, random.nextInt(-28, 28), random.nextInt(-28, 28));
            members.add(member);
            this.mobs.count(member);
        }
        PlayerSpots players = SpawnWorld.playersIn(places);
        PlayerCaps caps = SpawnWorld.capsOf(this.mobs.capture(players));

        int[] expected = new int[players.size()];
        for (int player = 0; player < expected.length; player++) {
            for (SpawnMember member : members) {
                expected[player] += players.isNear(player, member.chunkX, member.chunkZ) ? 1 : 0;
            }
            assertEquals(expected[player], caps.count(player, ANIMAL));
        }
        for (int x = -32; x < 32; x++) {
            for (int z = -32; z < 32; z++) {
                boolean hasRoom = false;
                for (int player = 0; player < expected.length; player++) {
                    hasRoom |= players.isNear(player, x, z) && expected[player] < MAX_ANIMALS;
                }
                assertEquals(hasRoom, caps.hasRoom(ANIMAL, x, z), "chunk " + x + ", " + z);
            }
        }
    }
}
