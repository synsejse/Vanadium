package com.synsenetwork.vanadium.navigation;

import net.minecraft.world.level.pathfinder.PathType;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

final class PathTypeTableTest {
    @Test
    void aSearchFindsOnlyWhatItHasNotedItself() {
        PathTypeTable table = new PathTypeTable();
        long first = table.beginSearch();
        assertNull(table.get(first, 0, 0, 0));
        table.put(first, 0, 0, 0, PathType.WALKABLE);
        table.put(first, -1, -1, -1, PathType.OPEN);
        assertEquals(PathType.WALKABLE, table.get(first, 0, 0, 0));
        assertEquals(PathType.OPEN, table.get(first, -1, -1, -1));

        // One within the first, which goes on afterwards.
        long second = table.beginSearch();
        assertNull(table.get(second, 0, 0, 0));
        table.put(second, 0, 0, 0, PathType.LAVA);
        assertEquals(PathType.LAVA, table.get(second, 0, 0, 0));
        assertNull(table.get(first, 0, 0, 0));
        assertEquals(PathType.OPEN, table.get(first, -1, -1, -1));
    }

    @Test
    void aBlockTakesThePlaceOfAnotherWithItsSlot() {
        PathTypeTable table = new PathTypeTable();
        long search = table.beginSearch();
        table.put(search, 3, 70, 5, PathType.WALKABLE);
        table.put(search, 3 + 32, 70, 5 - 32, PathType.WATER);
        assertNull(table.get(search, 3, 70, 5));
        assertEquals(PathType.WATER, table.get(search, 3 + 32, 70, 5 - 32));
    }
}
