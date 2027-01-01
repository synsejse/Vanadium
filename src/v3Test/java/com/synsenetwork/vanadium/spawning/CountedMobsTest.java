package com.synsenetwork.vanadium.spawning;

import net.minecraft.world.entity.MobCategory;
import org.junit.jupiter.api.Test;

import java.util.Objects;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The server thread's numbers, and what of them gets into a request. */
final class CountedMobsTest {
    private static final MobCategory ANIMAL = MobCategory.CREATURE;
    private static final PlayerSpots PLAYERS = SpawnWorld.playersIn(0, 0);

    private final CountedMobs mobs = new CountedMobs();

    /** A hot chunk elsewhere is not copied again because one mob moves. */
    @Test
    void requestHasOnlyTheChunksThatChanged() {
        SpawnWorld.addPack(this.mobs, MobCategory.MONSTER, 1000, 50, 50);
        SpawnMember walker = SpawnWorld.mob(ANIMAL, -1, -1);
        this.mobs.count(walker);
        assertEquals(2, this.mobs.capture(PLAYERS).columns().length);
        assertFalse(this.mobs.hasChanges());

        this.mobs.move(walker, -1, -1);
        assertFalse(this.mobs.hasChanges(), "a move within the chunk is a change");
        this.mobs.move(walker, 0, -1);
        CountRequest moved = this.mobs.capture(PLAYERS);
        assertEquals(2, moved.revision());
        assertEquals(2, moved.columns().length);
        assertNull(SpawnWorld.columnOf(moved, -1, -1), "the chunk that it left still has mobs");
        assertEquals(1, animalsIn(moved, 0, -1));
        assertEquals(1, this.mobs.total(ANIMAL));
    }

    @Test
    void capturedNumbersDoNotChange() {
        SpawnMember first = SpawnWorld.mob(ANIMAL, 0, 0);
        this.mobs.count(first);
        CountRequest before = this.mobs.capture(PLAYERS);
        SpawnWorld.addPack(this.mobs, ANIMAL, 3, 0, 0);
        this.mobs.uncount(first);

        assertEquals(1, animalsIn(before, 0, 0));
        assertEquals(3, animalsIn(this.mobs.capture(PLAYERS), 0, 0));
    }

    /** It dies, becomes persistent or leaves, perhaps more than one of these. */
    @Test
    void mobsAreCountedAndForgottenOnce() {
        SpawnMember mob = SpawnWorld.mob(ANIMAL, 0, 0);
        this.mobs.count(mob);
        this.mobs.count(mob);
        assertEquals(1, this.mobs.total(ANIMAL));

        this.mobs.uncount(mob);
        this.mobs.uncount(mob);
        assertEquals(0, this.mobs.total(ANIMAL));
        assertTrue(this.mobs.totals().isEmpty());

        // A persistent one goes on walking.
        this.mobs.move(mob, 5, 5);
        this.mobs.count(mob);
        assertEquals(1, animalsIn(this.mobs.capture(PLAYERS), 5, 5));
    }

    @Test
    void othersThanMobsCountForTheLevelOnly() {
        this.mobs.count(new SpawnMember(ANIMAL, false, 0, 0));
        assertEquals(1, this.mobs.total(ANIMAL));
        assertEquals(0, animalsIn(this.mobs.capture(PLAYERS), 0, 0));
    }

    @Test
    void chargesFollowTheirMobs() {
        SpawnMember first = SpawnWorld.mob(MobCategory.MONSTER, 0, 0);
        SpawnMember second = SpawnWorld.mob(MobCategory.MONSTER, 0, 0);
        this.mobs.count(first);
        this.mobs.count(second);
        // Equal ones of two mobs must not become one.
        this.mobs.setCharge(first, new MobCharge(1, 2, 3, 0.7));
        this.mobs.setCharge(second, new MobCharge(1, 2, 3, 0.7));
        ColumnCount both = Objects.requireNonNull(SpawnWorld.columnOf(this.mobs.capture(PLAYERS), 0, 0));
        assertEquals(2, both.charges().length);

        this.mobs.setCharge(first, new MobCharge(1, 2, 3, 0.7));
        assertFalse(this.mobs.hasChanges(), "the same charge is a change");
        SpawnWorld.addPack(this.mobs, ANIMAL, 1, 0, 0);
        ColumnCount same = Objects.requireNonNull(SpawnWorld.columnOf(this.mobs.capture(PLAYERS), 0, 0));
        assertSame(both.charges(), same.charges(), "charges were copied that had not changed");

        this.mobs.uncount(first);
        this.mobs.move(second, 0, 1);
        CountRequest request = this.mobs.capture(PLAYERS);
        assertEquals(0, Objects.requireNonNull(SpawnWorld.columnOf(request, 0, 0)).charges().length);
        assertArrayEquals(new MobCharge[] {second.charge},
                Objects.requireNonNull(SpawnWorld.columnOf(request, 0, 1)).charges());
    }

    /** While a count is on its way, mobs that came since take room, but not those that have gone again. */
    @Test
    void arrivalsTakeRoomUntilACensusHasThem() {
        PlayerCaps empty = SpawnWorld.capsOf(this.mobs.capture(PLAYERS));
        SpawnMember dead = SpawnWorld.mob(ANIMAL, 0, 0);
        this.mobs.count(dead);
        SpawnWorld.addPack(this.mobs, ANIMAL, ANIMAL.getMaxInstancesPerChunk(), 0, 0);
        assertFalse(this.hasRoom(empty));

        CountRequest second = this.mobs.capture(PLAYERS);
        this.mobs.forgetArrivals(second.revision() - 1);
        assertFalse(this.hasRoom(empty), "a count that is not done has made room");
        this.mobs.forgetArrivals(second.revision());
        assertTrue(this.hasRoom(empty), "the arrivals count twice once a census has them");

        SpawnWorld.addPack(this.mobs, ANIMAL, ANIMAL.getMaxInstancesPerChunk() - 1, 0, 0);
        SpawnMember last = SpawnWorld.mob(ANIMAL, 0, 0);
        this.mobs.count(last);
        assertFalse(this.hasRoom(empty));
        this.mobs.uncount(last);
        assertTrue(this.hasRoom(empty), "a mob that has gone still takes room");
    }

    @Test
    void tooManyArrivalsAreNoticedUntilACensusHasThem() {
        SpawnWorld.addPack(this.mobs, ANIMAL, CountedMobs.MAX_ARRIVALS, 0, 0);
        assertFalse(this.mobs.isMissingArrivals(0));
        SpawnWorld.addPack(this.mobs, ANIMAL, 1, 0, 0);
        assertTrue(this.mobs.isMissingArrivals(0));

        CountRequest request = this.mobs.capture(PLAYERS);
        assertTrue(this.mobs.isMissingArrivals(request.revision() - 1));
        assertFalse(this.mobs.isMissingArrivals(request.revision()));
        assertEquals(CountedMobs.MAX_ARRIVALS + 1, animalsIn(request, 0, 0));
    }

    private boolean hasRoom(PlayerCaps caps) {
        MobHeadroom headroom = new MobHeadroom(caps);
        this.mobs.addArrivals(headroom, new SpawnPotential(ChargeField.EMPTY));
        return headroom.hasRoom(ANIMAL, 0, 0);
    }

    private static int animalsIn(CountRequest request, int chunkX, int chunkZ) {
        ColumnCount column = SpawnWorld.columnOf(request, chunkX, chunkZ);
        assertNotNull(column, "the request lacks a chunk with mobs");
        return column.mobs()[ANIMAL.ordinal()];
    }
}
