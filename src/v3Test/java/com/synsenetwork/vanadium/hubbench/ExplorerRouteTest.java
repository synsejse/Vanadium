package com.synsenetwork.vanadium.hubbench;

import net.minecraft.core.Direction;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class ExplorerRouteTest {
    /** As far to each side as chunks are generated for a player with a view distance of 6, and a few more. */
    private static final int GENERATED = 10;

    @Test
    void theFirstIsTheSameForAnyNumber() {
        ExplorerRoute first = new ExplorerRoute("Explorer", Direction.EAST, new Vec3(8.5, 160, 8.5));
        for (int explorers = 1; explorers <= 4; explorers++) {
            assertEquals(first, ExplorerRoute.of(explorers).getFirst());
            assertEquals(explorers, ExplorerRoute.of(explorers).size());
        }
        assertEquals(new ChunkPos(0, 0), first.startChunk());
        assertEquals(new ChunkPos(7, -3), first.ahead(new ChunkPos(5, -3), 2));
    }

    @Test
    void thereAreRoutesForFourAtMost() {
        assertEquals(List.of(), ExplorerRoute.of(0));
        assertThrows(IllegalArgumentException.class, () -> ExplorerRoute.of(5));
        assertThrows(IllegalArgumentException.class, () -> ExplorerRoute.of(-1));
    }

    @Test
    void theDistanceCountsOnlyAlongTheRoute() {
        for (ExplorerRoute route : ExplorerRoute.of(4)) {
            assertEquals(0, route.distance(route.start()));
            assertEquals(37.5, route.distance(route.at(37.5)));
            assertEquals(-2, route.distance(route.at(-2)));

            Direction side = route.heading().getClockWise();
            Vec3 aside = route.at(20).add(side.getStepX() * 5, 3, side.getStepZ() * 5);
            assertEquals(20, route.distance(aside));
        }
    }

    @Test
    void whatIsGeneratedForOneCountsForNoOther() {
        List<ExplorerRoute> routes = ExplorerRoute.of(4);
        for (ExplorerRoute route : routes) {
            for (int flown = 0; flown <= 100; flown++) {
                ChunkPos centre = route.ahead(route.startChunk(), flown);
                for (int dx = -GENERATED; dx <= GENERATED; dx++) {
                    for (int dz = -GENERATED; dz <= GENERATED; dz++) {
                        ChunkPos chunk = new ChunkPos(centre.x() + dx, centre.z() + dz);
                        for (ExplorerRoute other : routes) {
                            assertEquals(other == route, other.covers(chunk), other.name() + " at " + chunk);
                        }
                    }
                }
            }
        }
    }

    @Test
    void whatIsFarBehindOrAsideIsNotCovered() {
        ExplorerRoute north = ExplorerRoute.of(4).getLast();
        ChunkPos start = north.startChunk();

        assertEquals(new ChunkPos(0, -32), start);
        assertTrue(north.covers(north.ahead(start, 1_000)));
        assertFalse(north.covers(north.ahead(start, -13)));
        assertFalse(north.covers(new ChunkPos(start.x() + 13, start.z() - 50)));
    }
}
